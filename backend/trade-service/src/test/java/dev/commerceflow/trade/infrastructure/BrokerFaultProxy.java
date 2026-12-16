package dev.commerceflow.trade.infrastructure;

import java.io.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.apache.rocketmq.remoting.protocol.RemotingCommand;
import org.apache.rocketmq.remoting.protocol.RequestCode;

/** Loopback, test-only remoting frame filter. Never runs in the application. */
final class BrokerFaultProxy implements AutoCloseable {
    enum Mode { REQUEST, RESPONSE }
    record Rule(Mode mode,String group,long offset) {}
    private final ServerSocket listener;
    private final int upstreamPort;
    private final ExecutorService threads=Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Socket> sockets=ConcurrentHashMap.newKeySet();
    private final Set<Socket> faultClients=ConcurrentHashMap.newKeySet();
    private final Queue<Throwable> errors=new ConcurrentLinkedQueue<>();
    private volatile boolean closed;
    private volatile Rule rule;
    final AtomicInteger droppedRequests=new AtomicInteger(),droppedResponses=new AtomicInteger();
    volatile Boolean observedOneway;
    volatile Integer responseCode;

    BrokerFaultProxy(int upstreamPort) throws IOException {
        this.upstreamPort=upstreamPort;
        ServerSocket bound;
        do {
            bound=new ServerSocket();bound.bind(new InetSocketAddress("127.0.0.1",0));
            if(bound.getLocalPort()>=65535 || bound.getLocalPort()==upstreamPort){bound.close();bound=null;}
        }while(bound==null);
        listener=bound;
        threads.submit(()->{
            while(!closed)try {
                Socket client=listener.accept();sockets.add(client);
                Socket broker=new Socket();sockets.add(broker);broker.connect(new InetSocketAddress("127.0.0.1",upstreamPort),3000);
                var pending=ConcurrentHashMap.<Integer>newKeySet();
                threads.submit(()->pump(client,broker,true,pending));
                threads.submit(()->pump(broker,client,false,pending));
            } catch(Exception failure){record(failure);}
        });
    }
    int port(){return listener.getLocalPort();}
    void arm(Mode mode,String group,long offset){
        if(rule!=null)throw new IllegalStateException("One fault per proxy fixture");
        rule=new Rule(mode,group,offset);
    }
    void disarm(){rule=null;}
    boolean faultConnectionsClosed(){return faultClients.isEmpty();}
    void reset(){disarm();droppedRequests.set(0);droppedResponses.set(0);observedOneway=null;responseCode=null;assertHealthy();}
    private void pump(Socket from,Socket to,boolean request,Set<Integer> pending){
        try {
            var input=new DataInputStream(from.getInputStream());var output=new DataOutputStream(to.getOutputStream());
            while(!closed){
                int length=input.readInt();
                if(length<4||length>16*1024*1024)throw new IOException("Invalid remoting frame length");
                byte[] frame=input.readNBytes(length);if(frame.length!=length)throw new EOFException();
                var command=RemotingCommand.decode(frame);var active=rule;
                if(request && active!=null && command.getCode()==RequestCode.UPDATE_CONSUMER_OFFSET){
                    var fields=command.getExtFields();
                    if(fields!=null && active.group().equals(fields.get("consumerGroup"))
                            && Long.toString(active.offset()).equals(fields.get("commitOffset"))){
                        faultClients.add(from);
                        if(observedOneway==null)observedOneway=command.isOnewayRPC();
                        if(active.mode()==Mode.REQUEST){droppedRequests.incrementAndGet();continue;}
                        if(!command.isOnewayRPC())pending.add(command.getOpaque());
                    }
                }
                if(!request && command.isResponseType() && pending.remove(command.getOpaque())){
                    responseCode=command.getCode();droppedResponses.incrementAndGet();continue;
                }
                output.writeInt(length);output.write(frame);output.flush();
            }
        } catch(Exception failure){record(failure);}
        finally{closeSocket(from);closeSocket(to);}
    }
    private void record(Exception failure){if(!closed && !(failure instanceof EOFException) && !(failure instanceof SocketException))errors.add(failure);}
    private void closeSocket(Socket socket){try{socket.close();}catch(IOException ignored){}sockets.remove(socket);faultClients.remove(socket);}
    void assertHealthy(){if(!errors.isEmpty())throw new AssertionError("Fault proxy failed",errors.peek());}
    @Override public void close(){
        closed=true;try{listener.close();}catch(IOException ignored){}
        for(var socket:sockets)closeSocket(socket);
        threads.shutdownNow();
        try{if(!threads.awaitTermination(5,TimeUnit.SECONDS))throw new AssertionError("Fault proxy threads did not stop");}
        catch(InterruptedException interrupted){Thread.currentThread().interrupt();throw new AssertionError(interrupted);}
        assertHealthy();
    }
}
