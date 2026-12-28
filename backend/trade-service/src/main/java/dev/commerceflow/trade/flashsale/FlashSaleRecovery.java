package dev.commerceflow.trade.flashsale;

import dev.commerceflow.trade.payments.OrderClosure;
import java.util.*;
import org.springframework.context.annotation.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Component;

@Component
@Profile("database & flash-sale-orders & flash-sale-recovery")
@EnableScheduling
public class FlashSaleRecovery {
    private final FlashSaleRecoveryStore store;
    private final FlashSaleService sales;
    private final FlashSaleRedis redis;
    private final OrderClosure closure;

    public FlashSaleRecovery(FlashSaleRecoveryStore store,FlashSaleService sales,FlashSaleRedis redis,OrderClosure closure) {
        this.store=store; this.sales=sales; this.redis=redis; this.closure=closure;
    }

    @Bean(defaultCandidate=false)
    static ThreadPoolTaskScheduler flashSaleRecoveryScheduler() {
        var scheduler=new ThreadPoolTaskScheduler(); scheduler.setThreadNamePrefix("flash-sale-recovery-"); return scheduler;
    }

    public boolean runOnce(UUID requested) {
        var claim=store.claim(requested); if(claim==null) return false;
        try {
            var snapshot=store.snapshot(claim); if(snapshot==null) return true;
            var activity=sales.activity(claim.activity());
            if(!claim.epoch().equals(activity.epoch())) { store.defer(claim,"FLASH_SALE_EPOCH_CHANGED",60); return true; }
            switch(snapshot.state()) {
                case "RELEASING" -> release(claim,activity);
                case "REJECTED" -> { if(store.seal(claim,"ORDER_REJECTED")) release(claim,activity); }
                case "PREPARED","PENDING_ADMISSION","QUEUED" -> {
                    if(snapshot.expired()) {
                        if(store.seal(claim,"CHECKOUT_EXPIRED")) release(claim,activity);
                    } else if("QUEUED".equals(snapshot.state())) store.defer(claim,"WAITING_MQ",30);
                    else {
                        var outcome=redis.execute("LOOKUP",activity,claim.id(),Long.toString(claim.buyer()));
                        if("PREPARED".equals(snapshot.state()) && "PENDING".equals(outcome.decision()))
                            outcome=redis.execute("ADMIT",activity,claim.id(),Long.toString(claim.buyer()));
                        switch(outcome.decision()) {
                            case "ADMITTED" -> {
                                if(snapshot.shipping()) store.checkpoint(claim);
                                else store.defer(claim,"AWAITING_SHIPPING",30);
                            }
                            case "SOLD_OUT","ENDED","LIMIT","RETURNED","CANCELED" -> {
                                if(store.seal(claim,"ADMISSION_"+outcome.decision())) release(claim,activity);
                            }
                            case "NOT_STARTED","PENDING" -> store.defer(claim,"WAITING_ADMISSION",30);
                            default -> store.defer(claim,"REDIS_"+outcome.decision(),60);
                        }
                    }
                }
                case "ORDER_SUBMITTED" -> {
                    switch(store.orderAction(claim)) {
                        case RELEASE -> { if(store.seal(claim,"ORDER_CLOSED")) release(claim,activity); }
                        case CLOSE_PAYMENT -> {
                            closure.close(snapshot.order(),claim.buyer()); store.defer(claim,"CLOSURE_PENDING",1);
                        }
                        case WAIT -> store.defer(claim,"WAITING_ORDER_OR_RELEASE",30);
                        case DONE -> { /* Paid is a completed purchase; its qualification remains consumed. */ }
                    }
                }
                default -> store.defer(claim,"UNEXPECTED_ATTEMPT_STATE",60);
            }
        } catch(RuntimeException failure) {
            store.defer(claim,failure instanceof FlashSaleRedis.Unavailable?"REDIS_OUTCOME_UNKNOWN":failure.getClass().getSimpleName(),
                    Math.min(60,1<<Math.min(claim.attempt(),6)));
        }
        return true;
    }

    private void release(FlashSaleRecoveryStore.Claim claim,FlashSaleTypes.Activity activity) {
        var result=redis.execute("RELEASE",activity,claim.id(),Long.toString(claim.buyer()));
        if(Set.of("RETURNED","CANCELED").contains(result.decision())) store.finish(claim,result.decision());
        else store.defer(claim,"REDIS_RELEASE_"+result.decision(),60);
    }

    @Scheduled(fixedDelayString="${commerceflow.flash-sale.recovery-delay-ms:1000}",
            initialDelayString="${commerceflow.flash-sale.recovery-delay-ms:1000}",scheduler="flashSaleRecoveryScheduler")
    public void recover() {
        try { for(int i=0;i<20 && runOnce(null);i++) { /* Each claim owns its own commit boundary. */ } }
        catch(RuntimeException failure) { org.slf4j.LoggerFactory.getLogger(getClass()).warn("Flash-sale recovery retained; failure={}",failure.getClass().getSimpleName()); }
    }
}
