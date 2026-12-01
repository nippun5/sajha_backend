package com.sajha.backend.phone;

import com.sajha.backend.api.ApiProblem;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.Environment;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/**
 * Staging-only simulated phone verifier. It does NOT verify ownership.
 * Uses an isolated staging database and restricts test codes to allowlisted
 * phone numbers. Never activate this profile for a real user deployment.
 * One instance only: in-memory codes are lost on restart.
 */
@Component
@Profile("staging")
public final class StagingOtpVerifyClient implements PhoneVerifyGateway {
    private static final Logger LOG = LoggerFactory.getLogger(StagingOtpVerifyClient.class);
    private static final Pattern E164 = Pattern.compile("^\\+[1-9][0-9]{7,14}$");
    private static final String DB_ACK = "yes-isolated-test-data";
    private static final SecureRandom RANDOM = new SecureRandom();
    private record Pending(String code, Instant expiresAt) {}

    private final Set<String> allowedPhones;
    private final Map<String, Pending> codes = new ConcurrentHashMap<>();

    public StagingOtpVerifyClient(Environment env) {
        var profiles = Arrays.asList(env.getActiveProfiles());
        if (profiles.size() != 1 || !profiles.contains("staging")) {
            throw new IllegalStateException("Staging test OTP requires the sole Spring profile 'staging'.");
        }
        if (!"staging".equals(env.getProperty("SAJHA_ENVIRONMENT", "")) ||
            !"true".equalsIgnoreCase(env.getProperty("SAJHA_STAGING_OTP_ENABLED", ""))) {
            throw new IllegalStateException("Staging OTP requires explicit staging environment opt-in.");
        }
        if (!DB_ACK.equals(env.getProperty("SAJHA_STAGING_DB_CONFIRMED", ""))) {
            throw new IllegalStateException("Confirm use of an isolated test database first.");
        }
        String url = env.getProperty("spring.datasource.url", "");
        if (!url.startsWith("jdbc:mysql://") ||
            url.matches("(?i).*?(localhost|127\\.0\\.0\\.1|host\\.docker\\.internal).*")) {
            throw new IllegalStateException("Staging OTP requires a separate hosted MySQL test database.");
        }

        String raw = env.getProperty("SAJHA_STAGING_TEST_PHONES", "");
        allowedPhones = Arrays.stream(raw.split(","))
            .map(String::trim)
            .filter(s -> !s.isEmpty())
            .collect(Collectors.toUnmodifiableSet());
        if (allowedPhones.isEmpty() || allowedPhones.size() > 10 ||
            allowedPhones.stream().anyMatch(p -> !E164.matcher(p).matches())) {
            throw new IllegalStateException("Set 1-10 E.164 staging test numbers in SAJHA_STAGING_TEST_PHONES.");
        }
        LOG.warn("STAGING TEST OTP ENABLED for {} explicitly allowlisted numbers. NO PHONE OWNERSHIP IS VERIFIED.",
            allowedPhones.size());
    }

    @Override
    public void assertConfigured() { /* Configuration is checked fail-closed at startup. */ }

    @Override
    public void send(String phone) {
        ensureAllowed(phone);
        String code = "%06d".formatted(RANDOM.nextInt(1_000_000));
        codes.put(phone, new Pending(code, Instant.now().plusSeconds(600)));
        LOG.warn("SaJHa STAGING TEST OTP ending {}: {} (expires in 10 minutes)",
            phone.substring(phone.length() - 4), code);
    }

    @Override
    public boolean check(String phone, String code) {
        ensureAllowed(phone);
        Pending current = codes.get(phone);
        if (current == null) return false;
        if (!Instant.now().isBefore(current.expiresAt())) {
            codes.remove(phone, current);
            return false;
        }
        boolean matches = MessageDigest.isEqual(
            current.code().getBytes(StandardCharsets.UTF_8),
            (code == null ? "" : code).getBytes(StandardCharsets.UTF_8)
        );
        return matches && codes.remove(phone, current);
    }

    private void ensureAllowed(String phone) {
        if (phone == null || !allowedPhones.contains(phone)) {
            throw new ApiProblem(HttpStatus.FORBIDDEN, "STAGING_PHONE_NOT_ALLOWED",
                "Phone verification in staging is restricted to test accounts");
        }
    }
}
