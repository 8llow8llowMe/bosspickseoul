package com.followfollowme.bosspickseoul.global.config;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.apache.kafka.clients.CommonClientConfigs;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.config.SslConfigs;
import org.apache.kafka.common.security.scram.ScramLoginModule;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.kafka.KafkaProperties;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.PropertySource;

/**
 * 공유 Kafka 클러스터 인증 접속(SASL_SSL + SCRAM-SHA-512)을 Boot 의 Admin · Producer · Consumer 설정에 적용한다. (이슈 #668)
 *
 * <p>{@code KAFKA_SECURITY_PROTOCOL} 이 비었거나 {@code PLAINTEXT} 면 아무것도 바꾸지 않는다. 즉 새 키를 넣기 전에는
 * Kafka 설정이 이전과 같다. {@code SASL_SSL} 이면 필수 값을 모두 검사하고, 하나라도 비었거나 잘못됐으면 어떤 키가 문제인지만
 * 담아 기동을 멈춘다. 비밀번호와 {@code sasl.jaas.config} 는 로그 · 예외 메시지에 넣지 않는다.
 *
 * <p>키 이름은 자매 프로젝트(commerce-foundry {@code messaging-core})와 같아 공유 Kafka 인프라 설정을 그대로 쓴다.
 * 브로커 인증서는 사설 CA 가 서명하므로 CA PEM 묶음을 PEM truststore 로 신뢰하고, 호스트명 검증({@code https})은 유지한다.
 */
final class KafkaClientSecurity implements BeanPostProcessor {

    static final String PROTOCOL_KEY = "KAFKA_SECURITY_PROTOCOL";
    static final String MECHANISM_KEY = "KAFKA_SASL_MECHANISM";
    static final String USERNAME_KEY = "KAFKA_SASL_USERNAME";
    static final String PASSWORD_KEY = "KAFKA_SASL_PASSWORD";
    static final String CA_KEY = "KAFKA_SSL_CA_BASE64";

    private static final String PLAINTEXT = "PLAINTEXT";
    private static final String SASL_SSL = "SASL_SSL";
    private static final String SCRAM_SHA_512 = "SCRAM-SHA-512";
    private static final Pattern PEM_CERTIFICATE =
        Pattern.compile("-----BEGIN CERTIFICATE-----[A-Za-z0-9+/=\\s]+-----END CERTIFICATE-----");

    /** 비어 있으면 PLAINTEXT 그대로 둔다. */
    private final Map<String, String> settings;

    private KafkaClientSecurity(Map<String, String> settings) {
        this.settings = settings;
    }

    /**
     * 환경 값을 검사해 적용할 설정을 만든다.
     *
     * @throws IllegalStateException SASL_SSL 인데 필수 값이 없거나 잘못됐을 때, 또는 지원하지 않는 protocol 일 때
     */
    static KafkaClientSecurity from(ConfigurableEnvironment environment) {
        String protocol = trimmed(raw(environment, PROTOCOL_KEY));
        if (protocol == null || PLAINTEXT.equalsIgnoreCase(protocol)) {
            return new KafkaClientSecurity(Map.of());
        }
        if (!SASL_SSL.equalsIgnoreCase(protocol)) {
            throw new IllegalStateException(PROTOCOL_KEY + " 은 PLAINTEXT 또는 SASL_SSL 이어야 합니다");
        }

        List<String> violations = new ArrayList<>();
        String mechanism = trimmed(raw(environment, MECHANISM_KEY));
        String username = raw(environment, USERNAME_KEY);
        String password = raw(environment, PASSWORD_KEY);
        String ca = raw(environment, CA_KEY);
        if (!SCRAM_SHA_512.equals(mechanism)) {
            violations.add(MECHANISM_KEY + " 은 SCRAM-SHA-512 이어야 합니다");
        }
        if (!validCredential(username)) {
            violations.add(USERNAME_KEY + " 은 비어 있지 않고 제어 문자가 없어야 합니다");
        }
        if (!validCredential(password)) {
            violations.add(PASSWORD_KEY + " 는 비어 있지 않고 제어 문자가 없어야 합니다");
        }
        String pem = ca == null ? null : decodeCa(ca);
        if (pem == null) {
            violations.add(CA_KEY + " 는 X.509 CA 인증서 PEM 묶음을 한 줄 Base64 로 인코딩한 값이어야 합니다");
        }
        if (!violations.isEmpty()) {
            throw new IllegalStateException(
                PROTOCOL_KEY + "=SASL_SSL 인 Kafka 접속 설정이 올바르지 않습니다: " + String.join(", ", violations));
        }

        return new KafkaClientSecurity(Map.of(
            CommonClientConfigs.SECURITY_PROTOCOL_CONFIG, SASL_SSL,
            SaslConfigs.SASL_MECHANISM, SCRAM_SHA_512,
            SaslConfigs.SASL_JAAS_CONFIG,
            ScramLoginModule.class.getName() + " required username=" + quote(username) + " password=" + quote(password) + ";",
            SslConfigs.SSL_TRUSTSTORE_TYPE_CONFIG, "PEM",
            SslConfigs.SSL_TRUSTSTORE_CERTIFICATES_CONFIG, pem,
            SslConfigs.SSL_ENDPOINT_IDENTIFICATION_ALGORITHM_CONFIG, "https"
        ));
    }

    boolean enabled() {
        return !settings.isEmpty();
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) {
        // @ConfigurationProperties 바인딩은 before 단계에서 끝나므로 after 에서 덮어쓴다.
        if (enabled() && bean instanceof KafkaProperties kafka) {
            apply(kafka.getSecurity(), kafka.getSsl(), kafka.getProperties());
            apply(kafka.getAdmin().getSecurity(), kafka.getAdmin().getSsl(), kafka.getAdmin().getProperties());
            apply(kafka.getProducer().getSecurity(), kafka.getProducer().getSsl(), kafka.getProducer().getProperties());
            apply(kafka.getConsumer().getSecurity(), kafka.getConsumer().getSsl(), kafka.getConsumer().getProperties());
        }
        return bean;
    }

    private void apply(KafkaProperties.Security security, KafkaProperties.Ssl ssl, Map<String, String> properties) {
        // Boot 는 연결 정보의 protocol 을 나중에 덮어쓰고 클라이언트별 설정을 공통보다 우선하므로 모든 단계에 같은 값을 둔다.
        // 다른 truststore 경로 · SSL bundle 이 남아 있으면 PEM truststore 와 충돌하므로 비운다.
        security.setProtocol(SASL_SSL);
        ssl.setBundle(null);
        ssl.setTrustStoreLocation(null);
        ssl.setTrustStorePassword(null);
        ssl.setTrustStoreType(null);
        ssl.setTrustStoreCertificates(null);
        properties.remove(SslConfigs.SSL_ENGINE_FACTORY_CLASS_CONFIG);
        properties.remove(SslConfigs.SSL_TRUSTSTORE_LOCATION_CONFIG);
        properties.remove(SslConfigs.SSL_TRUSTSTORE_PASSWORD_CONFIG);
        properties.putAll(settings);
    }

    /**
     * 플레이스홀더를 풀지 않고 원문을 읽는다. Vault 에서 온 비밀번호에 {@code ${} 가 들어 있어도 그대로 SCRAM 에 넘기기 위해서다.
     */
    private static String raw(ConfigurableEnvironment environment, String key) {
        for (PropertySource<?> source : environment.getPropertySources()) {
            Object value = source.getProperty(key);
            if (value != null) {
                // 자격 증명은 앞뒤 공백도 값일 수 있으므로 자르지 않는다.
                String text = value.toString();
                return text.isBlank() ? null : text;
            }
        }
        return null;
    }

    private static String trimmed(String value) {
        return value == null ? null : value.strip();
    }

    private static boolean validCredential(String value) {
        return value != null && value.chars().noneMatch(Character::isISOControl);
    }

    /** JAAS 문자열 값: 역슬래시와 큰따옴표를 이스케이프하고 큰따옴표로 감싼다. */
    static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String decodeCa(String encoded) {
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded.replaceAll("\\s", ""));
            String pem = new String(decoded, StandardCharsets.US_ASCII);
            if (!PEM_CERTIFICATE.matcher(pem).find() || !PEM_CERTIFICATE.matcher(pem).replaceAll("").isBlank()) {
                return null;
            }
            Collection<? extends Certificate> certificates = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(decoded));
            boolean allCa = !certificates.isEmpty() && certificates.stream()
                .allMatch(cert -> cert instanceof X509Certificate x509 && x509.getBasicConstraints() >= 0);
            return allCa ? pem : null;
        } catch (IllegalArgumentException | CertificateException invalid) {
            // 디코더 · 인증서 파서의 오류 메시지에는 입력 일부가 섞일 수 있어 원인을 전달하지 않는다.
            return null;
        }
    }
}
