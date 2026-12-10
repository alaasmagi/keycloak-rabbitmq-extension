package com.alaasmagi.keycloak.events;

import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

import java.time.ZoneId;
import java.util.Locale;
import java.util.Set;

/**
 * Resolves the user fields shared by identity events and identity commands
 * ("fullName", "locale", "timeZone"), so both always carry the same values.
 *
 * <p>Per the event contract, "locale" and "timeZone" are always filled: an
 * invalid or missing value is replaced with the fallback instead of being
 * published, so the consumer's {@code BaseNotificationContent.Validate()}
 * never fails on them.
 * <ul>
 *   <li>timeZone: user attribute "timeZone" (IANA id), else {@value #DEFAULT_TIME_ZONE}</li>
 *   <li>locale: built-in user attribute "locale" (BCP 47 with region), else the
 *       realm's default locale, else {@value #DEFAULT_LOCALE}</li>
 * </ul>
 */
public final class RabbitMQUserContent {

    public static final String DEFAULT_LOCALE = "et-EE";
    public static final String DEFAULT_TIME_ZONE = "Europe/Tallinn";

    private static final String LOCALE_ATTRIBUTE = "locale";
    private static final String TIME_ZONE_ATTRIBUTE = "timeZone";
    private static final Set<Locale> AVAILABLE_LOCALES = Set.of(Locale.getAvailableLocales());

    private RabbitMQUserContent() {
    }

    /**
     * First and last name joined with a space. Falls back to the username,
     * then the email, because notification commands require a non-empty
     * "fullName". Returns null only if none of those is set.
     */
    public static String fullName(UserModel user) {
        String first = user.getFirstName();
        String last = user.getLastName();
        String full = ((first == null ? "" : first) + " " + (last == null ? "" : last)).trim();
        if (!full.isEmpty()) {
            return full;
        }
        if (user.getUsername() != null && !user.getUsername().isBlank()) {
            return user.getUsername();
        }
        return user.getEmail() != null && !user.getEmail().isBlank() ? user.getEmail() : null;
    }

    /**
     * The user's locale, else the realm's default locale, else
     * {@value #DEFAULT_LOCALE}. Either argument may be null.
     */
    public static String locale(RealmModel realm, UserModel user) {
        String userLocale = user == null ? null : normalizeLocale(user.getFirstAttribute(LOCALE_ATTRIBUTE));
        if (userLocale != null) {
            return userLocale;
        }
        String realmLocale = realm == null ? null : normalizeLocale(realm.getDefaultLocale());
        return realmLocale != null ? realmLocale : DEFAULT_LOCALE;
    }

    /** The user's IANA time zone, else {@value #DEFAULT_TIME_ZONE}. The user may be null. */
    public static String timeZone(UserModel user) {
        String userTimeZone = user == null ? null : normalizeTimeZone(user.getFirstAttribute(TIME_ZONE_ATTRIBUTE));
        return userTimeZone != null ? userTimeZone : DEFAULT_TIME_ZONE;
    }

    /**
     * Returns the canonical BCP 47 tag (e.g. "et-ee" -> "et-EE") if the value
     * is a known locale with both a language and a region, otherwise null.
     * A neutral tag such as "et" is rejected.
     */
    static String normalizeLocale(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        Locale parsed = Locale.forLanguageTag(value.trim());
        if (parsed.getLanguage().isEmpty() || parsed.getCountry().isEmpty()
                || !AVAILABLE_LOCALES.contains(parsed)) {
            return null;
        }
        return parsed.toLanguageTag();
    }

    /**
     * Returns the value if it is a region-based IANA time zone id (e.g.
     * "Europe/Tallinn"), otherwise null. Offsets such as "+02:00" are rejected.
     */
    static String normalizeTimeZone(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        return ZoneId.getAvailableZoneIds().contains(trimmed) ? trimmed : null;
    }
}
