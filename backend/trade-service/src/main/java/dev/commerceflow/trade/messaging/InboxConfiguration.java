package dev.commerceflow.trade.messaging;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.rocketmq.common.message.MessageQueue;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.*;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration(proxyBeanMethods=false)
@Profile("database & messaging & inbox")
@EnableScheduling
public class InboxConfiguration {
    @Bean NotificationInbox notificationInbox(JdbcTemplate jdbc, PlatformTransactionManager manager,ObjectMapper json) {
        return new NotificationInbox(jdbc,manager,json);
    }
    @Bean(initMethod="start",destroyMethod="close") NotificationConsumer notificationConsumer(
            RocketMqTransport transport,NotificationInbox inbox,NotificationRecovery recovery,
            @Value("${commerceflow.inbox.group}") String group,
            @Value("${commerceflow.inbox.broker}") String broker,
            @Value("${commerceflow.inbox.queue-id}") int queue) {
        if(queue<0 || !broker.matches("[a-zA-Z0-9_-]{1,127}")) throw new IllegalArgumentException("Explicit queue required");
        var consumer=new NotificationConsumer(transport.consumer(group),new MessageQueue(transport.topic(),broker,queue),inbox);
        consumer.enableRecovery(recovery);return consumer;
    }
    @Bean NotificationRecovery notificationRecovery(JdbcTemplate jdbc,PlatformTransactionManager manager,NotificationInbox inbox){return new NotificationRecovery(jdbc,manager,inbox);}
    @Bean InboxJob inboxJob(NotificationConsumer consumer,NotificationRecovery recovery){return new InboxJob(consumer,recovery);}
    static final class InboxJob {
        private final NotificationConsumer consumer;
        private final NotificationRecovery recovery;
        InboxJob(NotificationConsumer consumer,NotificationRecovery recovery){this.consumer=consumer;this.recovery=recovery;}
        @Scheduled(fixedDelayString="${commerceflow.inbox.delay-ms:1000}",initialDelayString="${commerceflow.inbox.delay-ms:1000}")
        public void consume(){
            try{consumer.pollOnce();}
            catch(Exception failure){org.slf4j.LoggerFactory.getLogger(InboxJob.class).warn("Inbox retained; failure={}",failure.getClass().getSimpleName());}
            try{recovery.runDue();}
            catch(Exception failure){org.slf4j.LoggerFactory.getLogger(InboxJob.class).warn("Recovery retained; failure={}",failure.getClass().getSimpleName());}
        }
    }
}
