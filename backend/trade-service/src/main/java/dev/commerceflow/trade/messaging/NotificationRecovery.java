package dev.commerceflow.trade.messaging;

import java.security.MessageDigest;
import java.util.*;
import org.apache.rocketmq.common.message.MessageExt;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.*;

/** SQL recovery queue, not RocketMQ's native retry/DLQ protocol. */
public final class NotificationRecovery {
    @FunctionalInterface public interface Handler {void accept(String key,byte[] body) throws Exception;}
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final Handler inbox;
    public NotificationRecovery(JdbcTemplate jdbc,PlatformTransactionManager manager,NotificationInbox inbox){
        this(jdbc,manager,inbox::accept);
    }
    public NotificationRecovery(JdbcTemplate jdbc,PlatformTransactionManager manager,Handler inbox){
        this.jdbc=jdbc;this.tx=new TransactionTemplate(manager);this.inbox=inbox;
        tx.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
        jdbc.queryForList("SELECT attempts,lease_token FROM notification_failure LIMIT 0");
    }
    public void retain(MessageExt message,Exception failure) throws Exception {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Recovery owns commit boundary");
        byte[] raw=message.getBody()==null?new byte[0]:message.getBody();
        byte[] stored=raw.length>0 && raw.length<=60*1024?raw:null;
        String hash=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
        String key=message.getKeys();if(key!=null && key.length()>128)key=null;
        final String messageKey=key;
        tx.executeWithoutResult(s->jdbc.update("INSERT INTO notification_failure(topic,broker,queue_id,queue_offset,message_key,body,body_hash,state,next_attempt_at,last_error) "
            +"VALUES (?,?,?,?,?,?,?, ?,DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 2 SECOND),?) ON DUPLICATE KEY UPDATE id=id",
            message.getTopic(),message.getBrokerName(),message.getQueueId(),message.getQueueOffset(),messageKey,stored,hash,
            stored==null?"DEAD":"RETRY",failure.getClass().getSimpleName()));
    }
    /** Once handed off, only the durable recovery workflow may execute this original delivery. */
    public boolean retained(MessageExt message) throws Exception {
        var hashes=jdbc.queryForList("SELECT body_hash FROM notification_failure WHERE topic=? AND broker=? AND queue_id=? AND queue_offset=?",String.class,
            message.getTopic(),message.getBrokerName(),message.getQueueId(),message.getQueueOffset());
        if(hashes.isEmpty())return false;
        byte[] raw=message.getBody()==null?new byte[0]:message.getBody();
        if(!hashes.getFirst().equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw))))throw new IllegalStateException("Delivery origin reused with different body");
        return true;
    }
    public int runDue() {
        if(TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Recovery owns commit boundary");
        var claims=tx.execute(s->{
            var rows=jdbc.queryForList("SELECT id,message_key,body,body_hash,attempts FROM notification_failure WHERE "
                +"(state='RETRY' AND next_attempt_at<=UTC_TIMESTAMP(6)) OR (state='PROCESSING' AND lease_until<=UTC_TIMESTAMP(6)) "
                +"ORDER BY next_attempt_at,id LIMIT 10 FOR UPDATE SKIP LOCKED");
            var result=new ArrayList<Map<String,Object>>();
            for(var row:rows){
                int attempts=((Number)row.get("attempts")).intValue();
                if(attempts>=3){jdbc.update("UPDATE notification_failure SET state='DEAD',lease_token=NULL,lease_until=NULL WHERE id=?",row.get("id"));continue;}
                String token=UUID.randomUUID().toString();row.put("token",token);row.put("attempts",attempts+1);
                jdbc.update("UPDATE notification_failure SET state='PROCESSING',attempts=?,lease_token=?,lease_until=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 30 SECOND) WHERE id=?",attempts+1,token,row.get("id"));result.add(row);
            }return result;
        });
        for(var row:claims){
            String state="DONE",error="NONE";
            try{
                byte[] body=(byte[])row.get("body");
                if(body==null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body)).equals(row.get("body_hash")))throw new IllegalArgumentException("Stored body changed");
                inbox.accept((String)row.get("message_key"),body);
            }
            catch(Exception failure){state=((Number)row.get("attempts")).intValue()>=3?"DEAD":"RETRY";error=failure.getClass().getSimpleName();}
            // A stale owner cannot overwrite a new replay/lease, even if its SQL effect committed.
            jdbc.update("UPDATE notification_failure SET state=?,last_error=?,next_attempt_at=DATE_ADD(UTC_TIMESTAMP(6),INTERVAL 4 SECOND),lease_token=NULL,lease_until=NULL "
                +"WHERE id=? AND state='PROCESSING' AND lease_token=? AND lease_until>UTC_TIMESTAMP(6)",state,error,row.get("id"),row.get("token"));
        }
        return claims.size();
    }
    public List<Map<String,Object>> dead(){return jdbc.queryForList("SELECT id,topic,broker,queue_id,queue_offset,state,attempts,replay_count,last_error,created_at FROM notification_failure WHERE state='DEAD' ORDER BY id LIMIT 50");}
    public String replay(long id,long actor,String request,String reason){
        if(request==null || !request.matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}") || reason==null || reason.isBlank() || reason.length()>200)throw new IllegalArgumentException("Replay identity and reason required");
        return tx.execute(s->{
            var row=jdbc.queryForMap("SELECT state,replay_count,body FROM notification_failure WHERE id=? FOR UPDATE",id);
            var existing=jdbc.queryForList("SELECT failure_id,actor_id,reason FROM notification_replay_audit WHERE request_id=?",request);
            if(!existing.isEmpty()){
                var old=existing.getFirst();if(((Number)old.get("failure_id")).longValue()!=id || ((Number)old.get("actor_id")).longValue()!=actor || !reason.equals(old.get("reason")))throw new IllegalStateException("Replay identity conflict");return row.get("state").toString();
            }
            if(!"DEAD".equals(row.get("state")) || ((Number)row.get("replay_count")).intValue()>=3 || row.get("body")==null)throw new IllegalStateException("Replay not allowed");
            jdbc.update("INSERT INTO notification_replay_audit(request_id,failure_id,actor_id,reason) VALUES (?,?,?,?)",request,id,actor,reason);
            jdbc.update("UPDATE notification_failure SET state='RETRY',attempts=0,replay_count=replay_count+1,next_attempt_at=UTC_TIMESTAMP(6),lease_token=NULL,lease_until=NULL WHERE id=?",id);
            return "RETRY";
        });
    }
}
