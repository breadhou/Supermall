package com.mall.module.seckill.mq;

import org.springframework.amqp.core.AcknowledgeMode;
import org.springframework.amqp.rabbit.config.SimpleRabbitListenerContainerFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.support.converter.MessageConverter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Dedicated RabbitMQ listener container factories for seckill order and DLQ
 * consumers so batching and prefetch settings are actually wired.
 */
@Configuration
public class SeckillRabbitConfig {

    @Bean
    public SimpleRabbitListenerContainerFactory seckillBatchListenerContainerFactory(
            ConnectionFactory connectionFactory,
            MessageConverter messageConverter,
            @Value("${mall.seckill.consumer.batch-size:32}") int batchSize,
            @Value("${mall.seckill.consumer.batch-receive-timeout-ms:10}") long receiveTimeoutMs,
            @Value("${mall.seckill.consumer.prefetch:100}") int consumerPrefetch
    ) {
        int effectiveBatchSize = Math.max(1, batchSize);
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setBatchListener(true);
        factory.setConsumerBatchEnabled(true);
        factory.setBatchSize(effectiveBatchSize);
        factory.setReceiveTimeout(Math.max(1L, receiveTimeoutMs));
        factory.setPrefetchCount(Math.max(consumerPrefetch, effectiveBatchSize * 2));
        return factory;
    }

    @Bean
    public SimpleRabbitListenerContainerFactory seckillDlqListenerContainerFactory(
            ConnectionFactory connectionFactory,
            MessageConverter messageConverter,
            @Value("${mall.seckill.compensation.prefetch:20}") int compensationPrefetch
    ) {
        SimpleRabbitListenerContainerFactory factory = new SimpleRabbitListenerContainerFactory();
        factory.setConnectionFactory(connectionFactory);
        factory.setMessageConverter(messageConverter);
        factory.setAcknowledgeMode(AcknowledgeMode.MANUAL);
        factory.setPrefetchCount(Math.max(1, compensationPrefetch));
        return factory;
    }
}
