package com.alaasmagi.keycloak.events;

import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public final class RabbitMQEmailEventPayloads {

    private RabbitMQEmailEventPayloads() {
    }

    /**
     * Milliseconds remaining until {@code expiresAt}, used as the AMQP
     * per-message expiration (TTL) for email commands so the broker drops a
     * code/link that has already outlived its own validity. Clamped to zero so
     * an already-expired instant never produces a negative TTL.
     */
    public static long expirationMillis(Instant expiresAt) {
        return Math.max(0L, Duration.between(Instant.now(), expiresAt).toMillis());
    }

    /**
     * Builds the "content" object for a user-facing email command, e.g.:
     * <pre>
     * {
     *   "userId": "...",
     *   "email": "user@example.com",
     *   "fullName": "Firstname Lastname",
     *   "locale": "et-EE",
     *   "timeZone": "Europe/Tallinn",
     *   "actionLink": "https://.../action-token?key=...",   // or "otpCode": "482913"
     *   "expiresAt": "2026-07-02T20:50:00.000Z",
     *   "validForMinutes": 10
     * }
     * </pre>
     * The {@code eventParameterName}/{@code eventParameterValue} pair carries the
     * action-specific field ("actionLink" for verify/password-reset, "otpCode"
     * for 2FA). {@code validForMinutes} is derived from the realm's configured
     * action-token/OTP lifespan, never hard-coded. "fullName", "locale" and
     * "timeZone" are always filled (see {@link RabbitMQUserContent}), as the
     * consumer's {@code BaseNotificationContent.Validate()} requires them.
     */
    public static Map<String, Object> build(RealmModel realm, UserModel user, String eventParameterName,
                                            Object eventParameterValue, Instant expiresAt, int validityInSecs) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("userId", user.getId());
        content.put("email", user.getEmail());
        content.put("fullName", RabbitMQUserContent.fullName(user));
        content.put("locale", RabbitMQUserContent.locale(realm, user));
        content.put("timeZone", RabbitMQUserContent.timeZone(user));
        content.put(eventParameterName, eventParameterValue);
        content.put("expiresAt", RabbitMQEventEnvelope.formatTimestamp(expiresAt));
        content.put("validForMinutes", validityInSecs / 60);
        return content;
    }

    public static Map<String, Object> buildMessage(String action, String realmName,
                                                   Map<String, Object> content) {
        Map<String, Object> message = RabbitMQEventEnvelope.build(action, realmName);
        message.put("content", content);
        return message;
    }
}
