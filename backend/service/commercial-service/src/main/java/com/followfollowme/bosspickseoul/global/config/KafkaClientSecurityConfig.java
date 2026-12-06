package com.followfollowme.bosspickseoul.global.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * 공유 Kafka 인증 접속(SASL_SSL) 설정을 등록한다. 규칙은 {@link KafkaClientSecurity} 참고.
 *
 * <p>{@code KAFKA_SECURITY_PROTOCOL} 을 비우거나 PLAINTEXT 로 두면 Kafka 설정을 건드리지 않는다.
 * BeanPostProcessor 는 다른 빈보다 먼저 만들어지므로 static 으로 선언해 이 설정 클래스를 일찍 만들지 않게 한다.
 */
@Configuration
public class KafkaClientSecurityConfig {

    @Bean
    static KafkaClientSecurity kafkaClientSecurity(ConfigurableEnvironment environment) {
        return KafkaClientSecurity.from(environment);
    }
}
