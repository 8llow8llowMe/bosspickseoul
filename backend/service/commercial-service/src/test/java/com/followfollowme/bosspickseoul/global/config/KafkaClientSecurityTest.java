package com.followfollowme.bosspickseoul.global.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.config.SslConfigs;
import org.apache.kafka.common.config.types.Password;
import org.apache.kafka.common.security.JaasContext;
import org.apache.kafka.common.security.scram.ScramLoginModule;
import org.apache.kafka.common.security.ssl.DefaultSslEngineFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.kafka.KafkaAutoConfiguration;
import org.springframework.boot.test.context.assertj.AssertableApplicationContext;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.kafka.core.ConsumerFactory;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.ProducerFactory;

/**
 * 공유 Kafka 인증 접속 설정이 Boot 가 만드는 Admin · Producer · Consumer 설정에 어떻게 반영되는지 본다. (이슈 #668)
 */
class KafkaClientSecurityTest {

    private static final String USERNAME = "sample-user";
    /** JAAS 따옴표 · 역슬래시 이스케이프와 플레이스홀더 미해석을 함께 확인하는 값이다. 실제 비밀번호가 아니다. */
    private static final String PASSWORD = "sample\"\\;${kafka.test.replacement}password";

    /** application.yml 의 Kafka 설정 중 클라이언트 설정에 영향을 주는 값만 옮겨 둔다. */
    private final ApplicationContextRunner kafkaOnly = new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(KafkaAutoConfiguration.class))
        .withPropertyValues(
            "spring.kafka.bootstrap-servers=kafka.example.test:9093",
            "spring.kafka.producer.acks=1",
            "spring.kafka.producer.properties[max.block.ms]=1000",
            "spring.kafka.consumer.group-id=commercial-ranking"
        );

    private final ApplicationContextRunner runner = kafkaOnly.withUserConfiguration(KafkaClientSecurityConfig.class);

    @Test
    @DisplayName("새 키가 없으면 Kafka 설정이 이 설정을 넣기 전과 완전히 같다")
    void noKeysKeepsEffectiveConfigUnchanged() {
        kafkaOnly.run(before -> runner.run(after -> {
            assertThat(after).hasNotFailed();
            assertThat(clientConfigs(after)).isEqualTo(clientConfigs(before));
            assertThat(clientConfigs(after)).allSatisfy(config -> assertThat(config)
                .doesNotContainKeys(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, SaslConfigs.SASL_MECHANISM,
                    SaslConfigs.SASL_JAAS_CONFIG, SslConfigs.SSL_TRUSTSTORE_CERTIFICATES_CONFIG));
        }));
    }

    @Test
    @DisplayName("PLAINTEXT 를 명시하거나 빈 문자열이 주입돼도(compose 기본) 설정이 같다")
    void explicitPlaintextOrBlankKeepsEffectiveConfigUnchanged() {
        kafkaOnly.run(before -> {
            runner.withPropertyValues("KAFKA_SECURITY_PROTOCOL=PLAINTEXT", "KAFKA_SASL_USERNAME=staged-user")
                .run(after -> assertThat(clientConfigs(after)).isEqualTo(clientConfigs(before)));
            runner.withPropertyValues("KAFKA_SECURITY_PROTOCOL=", "KAFKA_SASL_PASSWORD=", "KAFKA_SSL_CA_BASE64=")
                .run(after -> assertThat(clientConfigs(after)).isEqualTo(clientConfigs(before)));
        });
    }

    @Test
    @DisplayName("SASL_SSL 이면 Admin · Producer · Consumer 모두 SCRAM 자격 증명과 제공된 CA 만 신뢰한다")
    void saslSslAppliesToAllClients() throws Exception {
        String pem = testCaPem();

        runner.withPropertyValues(
            "KAFKA_SECURITY_PROTOCOL=SASL_SSL",
            "KAFKA_SASL_MECHANISM=SCRAM-SHA-512",
            "KAFKA_SASL_USERNAME=" + USERNAME,
            "KAFKA_SASL_PASSWORD=" + PASSWORD,
            "kafka.test.replacement=wrong",
            "KAFKA_SSL_CA_BASE64=" + Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.US_ASCII)),
            // 클라이언트별로 다른 값이 남아 있어도 인증 설정이 이긴다.
            "spring.kafka.producer.security.protocol=PLAINTEXT",
            "spring.kafka.consumer.properties[sasl.mechanism]=PLAIN",
            "spring.kafka.admin.properties[ssl.endpoint.identification.algorithm]="
        ).run(context -> {
            assertThat(context).hasNotFailed();
            List<Map<String, Object>> configs = clientConfigs(context);
            for (Map<String, Object> config : configs) {
                assertThat(config)
                    .containsEntry(CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, "SASL_SSL")
                    .containsEntry(SaslConfigs.SASL_MECHANISM, "SCRAM-SHA-512")
                    .containsEntry(SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG, "PEM")
                    .containsEntry(SslConfigs.SSL_TRUSTSTORE_CERTIFICATES_CONFIG, pem)
                    .containsEntry(SslConfigs.SSL_ENDPOINT_IDENTIFICATION_ALGORITHM_CONFIG, "https")
                    .doesNotContainKey(SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG);

                Map<String, Object> loginConfig = new HashMap<>(config);
                loginConfig.computeIfPresent(SaslConfigs.SASL_JAAS_CONFIG, (key, value) -> new Password((String) value));
                assertThat(JaasContext.loadClientContext(loginConfig).configurationEntries()).singleElement()
                    .satisfies(entry -> {
                        assertThat(entry.getLoginModuleName()).isEqualTo(ScramLoginModule.class.getName());
                        assertThat(entry.getOptions().get("username")).isEqualTo(USERNAME);
                        assertThat(entry.getOptions().get("password")).isEqualTo(PASSWORD);
                    });
            }
            // Kafka 클라이언트가 실제로 PEM truststore 를 만들 수 있는지까지 확인한다.
            try (DefaultSslEngineFactory engine = new DefaultSslEngineFactory()) {
                engine.configure(new AdminClientConfig(configs.getFirst()).values());
                assertThat(engine.truststore().size()).isEqualTo(1);
            }
        });
    }

    @Test
    @DisplayName("SASL_SSL 인데 필수 값이 비면 키 이름을 알려주며 기동을 멈추고 비밀번호는 메시지에 넣지 않는다")
    void saslSslWithMissingValuesFailsFast() {
        runner.withPropertyValues(
            "KAFKA_SECURITY_PROTOCOL=SASL_SSL",
            "KAFKA_SASL_MECHANISM=SCRAM-SHA-256",
            "KAFKA_SASL_PASSWORD=" + PASSWORD,
            "KAFKA_SSL_CA_BASE64=bm90LWEtY2VydGlmaWNhdGU="
        ).run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("KAFKA_SASL_MECHANISM")
                .hasMessageContaining("KAFKA_SASL_USERNAME")
                .hasMessageContaining("KAFKA_SSL_CA_BASE64")
                .hasMessageNotContaining("KAFKA_SASL_PASSWORD")
                .hasMessageNotContaining("password");
        });
    }

    @Test
    @DisplayName("지원하지 않는 protocol 은 PLAINTEXT 로 조용히 떨어지지 않고 기동을 멈춘다")
    void unknownProtocolFailsFast() {
        runner.withPropertyValues("KAFKA_SECURITY_PROTOCOL=SASL_PLAINTEXT").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).rootCause()
                .hasMessageContaining("KAFKA_SECURITY_PROTOCOL");
        });
    }

    private static List<Map<String, Object>> clientConfigs(AssertableApplicationContext context) {
        return List.of(
            context.getBean(KafkaAdmin.class).getConfigurationProperties(),
            context.getBean(ProducerFactory.class).getConfigurationProperties(),
            context.getBean(ConsumerFactory.class).getConfigurationProperties()
        );
    }

    private static String testCaPem() throws IOException {
        // 테스트 전용 자체 서명 CA 인증서(개인 키 없음)다.
        return new ClassPathResource("kafka-test-ca.pem").getContentAsString(StandardCharsets.US_ASCII);
    }
}
