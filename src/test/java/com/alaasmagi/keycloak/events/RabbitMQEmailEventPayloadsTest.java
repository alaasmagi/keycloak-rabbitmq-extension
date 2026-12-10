package com.alaasmagi.keycloak.events;

import org.junit.jupiter.api.Test;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

import java.lang.reflect.Proxy;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RabbitMQEmailEventPayloadsTest {

    @Test
    void buildsEmailContentWithFullNameLocaleAndMinuteExpiry() {
        UserModel user = user("user-123", "person@example.com", "Test", "User", "en-GB", "Europe/Helsinki");

        Map<String, Object> content = RabbitMQEmailEventPayloads.build(
                realm(null),
                user,
                "actionLink",
                "https://identity.example/reset",
                Instant.parse("2026-07-02T20:45:00Z"),
                3600
        );

        assertEquals("user-123", content.get("userId"));
        assertEquals("person@example.com", content.get("email"));
        assertEquals("Test User", content.get("fullName"));
        assertEquals("https://identity.example/reset", content.get("actionLink"));
        assertEquals("2026-07-02T20:45:00.000Z", content.get("expiresAt"));
        assertEquals(60, content.get("validForMinutes"));
        assertEquals("en-GB", content.get("locale"));
        assertEquals("Europe/Helsinki", content.get("timeZone"));
    }

    @Test
    void fillsFullNameLocaleAndTimeZoneFallbacksWhenMissing() {
        UserModel user = user("user-123", "person@example.com", null, null, " ", null);

        Map<String, Object> content = RabbitMQEmailEventPayloads.build(
                realm(null),
                user,
                "otpCode",
                "123456",
                Instant.parse("2026-07-02T20:50:00Z"),
                300
        );

        assertEquals("123456", content.get("otpCode"));
        assertEquals("username", content.get("fullName"));
        assertEquals("et-EE", content.get("locale"));
        assertEquals("Europe/Tallinn", content.get("timeZone"));
    }

    @Test
    void invalidLocaleFallsBackToRealmDefaultThenPlatformDefault() {
        UserModel neutral = user("user-123", "person@example.com", "A", "B", "et", null);
        UserModel garbage = user("user-123", "person@example.com", "A", "B", "not a locale", null);

        assertEquals("fi-FI", RabbitMQUserContent.locale(realm("fi-FI"), neutral));
        assertEquals("et-EE", RabbitMQUserContent.locale(realm("en"), garbage));
        assertEquals("et-EE", RabbitMQUserContent.locale(null, null));
        assertEquals("en-GB", RabbitMQUserContent.locale(null,
                user("user-123", "person@example.com", "A", "B", "en-gb", null)));
    }

    @Test
    void invalidTimeZoneFallsBackToTallinn() {
        assertEquals("Europe/Tallinn", RabbitMQUserContent.timeZone(
                user("user-123", "person@example.com", "A", "B", null, "+02:00")));
        assertEquals("Europe/Tallinn", RabbitMQUserContent.timeZone(
                user("user-123", "person@example.com", "A", "B", null, "Mars/Olympus")));
        assertEquals("Europe/Tallinn", RabbitMQUserContent.timeZone(null));
    }

    @Test
    void envelopeHasExactlyTheContractKeySetInOrder() {
        Map<String, Object> content = Map.of("userId", "user-123");

        Map<String, Object> message = RabbitMQEmailEventPayloads.buildMessage(
                DefaultEventTypes.EMAIL_OTP,
                "my-realm",
                content
        );

        // Exact key set AND order, per the contract.
        assertEquals(
                List.of("id", "source", "tenant", "action", "timestamp", "contentVersion", "content"),
                List.copyOf(message.keySet())
        );
        // The old "type" field must be gone entirely.
        assertFalse(message.containsKey("type"));

        assertEquals("identity-hub", message.get("source"));
        assertEquals("my-realm", message.get("tenant"));
        assertEquals("email-user-2fa-otp", message.get("action"));
        assertEquals("1.0", message.get("contentVersion"));
        assertEquals(content, message.get("content"));
        assertTrue(message.get("id") instanceof String);
        assertFalse(((String) message.get("id")).isBlank());
    }

    @Test
    void sourceIsAlwaysIdentityHubNeverRealmScoped() {
        Map<String, Object> a = RabbitMQEventEnvelope.build(DefaultEventTypes.USER_CREATED, "realm-one");
        Map<String, Object> b = RabbitMQEventEnvelope.build(DefaultEventTypes.USER_CREATED, "realm-two");

        assertEquals("identity-hub", a.get("source"));
        assertEquals("identity-hub", b.get("source"));
    }

    @Test
    void identityEventActionsMatchContract() {
        assertEquals("user-created", DefaultEventTypes.USER_CREATED);
        assertEquals("user-updated", DefaultEventTypes.USER_UPDATED);
        assertEquals("user-enabled", DefaultEventTypes.USER_ENABLED);
        assertEquals("user-disabled", DefaultEventTypes.USER_DISABLED);
        assertEquals("user-deleted", DefaultEventTypes.USER_DELETED);
        assertEquals("email-user-verify", DefaultEventTypes.VERIFY_EMAIL);
        assertEquals("email-user-password-reset", DefaultEventTypes.PASSWORD_RESET);
    }

    @Test
    void timestampAlwaysHasThreeFractionalDigits() {
        assertEquals("2026-11-12T10:15:30.000Z",
                RabbitMQEventEnvelope.formatTimestamp(Instant.parse("2026-11-12T10:15:30Z")));
        assertEquals("2026-11-12T10:15:30.123Z",
                RabbitMQEventEnvelope.formatTimestamp(Instant.parse("2026-11-12T10:15:30.123456Z")));
    }

    @Test
    void timestampIsMillisecondPrecisionNotNanoseconds() {
        Map<String, Object> message = RabbitMQEventEnvelope.build(DefaultEventTypes.USER_UPDATED, "my-realm");

        String timestamp = (String) message.get("timestamp");
        assertTrue(timestamp.endsWith("Z"));
        // No sub-millisecond digits: re-truncating to millis is a no-op.
        Instant parsed = Instant.parse(timestamp);
        assertEquals(parsed, parsed.truncatedTo(ChronoUnit.MILLIS));
    }

    @Test
    void routingKeyIsSourceTenantActionFromEnvelopeFields() {
        Map<String, Object> message = RabbitMQEventEnvelope.build(DefaultEventTypes.EMAIL_OTP, "my-realm");

        assertEquals("identity-hub.my-realm.email-user-2fa-otp", RabbitMQEventEnvelope.routingKey(message));
    }

    @Test
    void routingKeyRejectsDottedOrMissingSegments() {
        assertThrows(IllegalArgumentException.class, () -> RabbitMQEventEnvelope.routingKey(
                RabbitMQEventEnvelope.build(DefaultEventTypes.USER_CREATED, "my.realm")));
        assertThrows(IllegalArgumentException.class, () -> RabbitMQEventEnvelope.routingKey(
                RabbitMQEventEnvelope.build(DefaultEventTypes.USER_CREATED, null)));
    }

    @Test
    void expirationMillisClampsAlreadyExpiredToZero() {
        assertEquals(0L, RabbitMQEmailEventPayloads.expirationMillis(Instant.now().minusSeconds(60)));
    }

    private static UserModel user(String id, String email, String firstName, String lastName, String locale,
                                  String timeZone) {
        return (UserModel) Proxy.newProxyInstance(
                UserModel.class.getClassLoader(),
                new Class<?>[]{UserModel.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getId" -> id;
                    case "getEmail" -> email;
                    case "getFirstName" -> firstName;
                    case "getLastName" -> lastName;
                    case "getUsername" -> "username";
                    case "getFirstAttribute" -> switch ((String) args[0]) {
                        case "locale" -> locale;
                        case "timeZone" -> timeZone;
                        default -> null;
                    };
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }

    private static RealmModel realm(String defaultLocale) {
        return (RealmModel) Proxy.newProxyInstance(
                RealmModel.class.getClassLoader(),
                new Class<?>[]{RealmModel.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getDefaultLocale" -> defaultLocale;
                    default -> throw new UnsupportedOperationException(method.getName());
                }
        );
    }
}
