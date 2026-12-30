package dev.commerceflow.trade.flashsale;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** Per-process, non-waiting HTTP concurrency gate; SQL separately bounds each activity's backlog. */
@Component
@Profile("database")
public class FlashSaleLoadPolicy {
    private final Semaphore permits;
    private final int maxConcurrent,maxPending;
    private final AtomicInteger active=new AtomicInteger(),peak=new AtomicInteger();
    private final AtomicLong rejected=new AtomicLong();
    public FlashSaleLoadPolicy(@Value("${commerceflow.admission.max-concurrent-writes:8}") int concurrent,
            @Value("${commerceflow.admission.max-pending-attempts:128}") int pending) {
        if(concurrent<1 || concurrent>128 || pending<1 || pending>10000) throw new IllegalArgumentException("Invalid flash-sale load limits");
        maxConcurrent=concurrent;maxPending=pending;permits=new Semaphore(concurrent);
    }
    public boolean tryEnter() {
        if(!permits.tryAcquire()) {rejected.incrementAndGet();return false;}
        int count=active.incrementAndGet();peak.accumulateAndGet(count,Math::max);return true;
    }
    public void leave() {active.decrementAndGet();permits.release();}
    public int maxPending() {return maxPending;}
    public record Snapshot(int limit,int active,int lifetimePeak,long rejected) {}
    public Snapshot snapshot() {return new Snapshot(maxConcurrent,active.get(),peak.get(),rejected.get());}
    public static class QueueFull extends RuntimeException {}
}
