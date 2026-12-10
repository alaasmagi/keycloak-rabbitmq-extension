package com.alaasmagi.keycloak.events;

import com.alaasmagi.keycloak.rabbitmq.RabbitMQConnectionManager;
import com.alaasmagi.keycloak.observability.GlitchTipReporter;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.jboss.logging.Logger;
import org.keycloak.events.Event;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.admin.AdminEvent;
import org.keycloak.events.admin.OperationType;
import org.keycloak.events.admin.ResourceType;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.RealmModel;
import org.keycloak.models.UserModel;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Listens to Keycloak's user and admin events and publishes them to RabbitMQ.
 *
 * Covers:
 *  - user-created / user-deleted   (both self-service and admin-initiated)
 *  - user-updated                  (any profile change)
 *  - user-enabled / user-disabled  (ban/unban - see limitation note below)
 *
 * Every message uses the shared envelope built by {@link RabbitMQEventEnvelope}:
 * an "id", a "source" (always "identity-hub"), a "tenant" (the human-readable
 * realm name), an "action" (e.g. "user-created"), a "timestamp", a
 * "contentVersion" and a "content" object.
 *
 * IMPORTANT ARCHITECTURE NOTE: Keycloak never sends emails to end users directly
 * in this deployment. Every user-facing email (password reset, email
 * verification, 2FA codes, etc.) is dispatched as a RabbitMQ event that an
 * external email service consumes and turns into an actual email using its
 * own templates. For flows that need a real link/token/code (password reset,
 * email verification), the corresponding Keycloak Authenticator/RequiredAction
 * is replaced entirely by a dedicated extension in this project (see
 * RabbitMQPasswordResetAuthenticator, RabbitMQVerifyEmailRequiredAction) - this
 * generic Event Listener alone cannot supply those, since Keycloak does not
 * expose the actual link/token via the Event details map.
 *
 * NOTE on "tenant" / realm name:
 * All messages published by this project use the human-readable realm name
 * (e.g. "my-realm") in the "tenant" field, never Keycloak's internal realm
 * UUID. Event/AdminEvent objects only give us the UUID, so it is resolved to
 * the human-readable name via the KeycloakSession passed in at provider
 * creation time. The "source" field is always the literal "identity-hub".
 *
 * NOTE on "timestamp":
 * All messages published by this project use an ISO-8601 UTC string with
 * millisecond precision (e.g. "2026-07-02T20:45:00.000Z") for "timestamp",
 * not epoch milliseconds - this
 * deserializes directly into a .NET DateTime/DateTimeOffset without a custom
 * JSON converter.
 *
 * NOTE on user "content":
 * User messages carry a compact content object - userId, email, username,
 * fullName, locale and timeZone - resolved by looking the user up in the
 * session. locale and timeZone are always filled (see RabbitMQUserContent).
 * The only exception is user-deleted, whose content is just the userId, since
 * Keycloak no longer has a record for a user that has already been removed.
 *
 * NOTE on user.enabled / user.disabled:
 * Keycloak has no dedicated "ban" concept - the closest equivalent is toggling
 * a user's "Enabled" flag (Admin Console -> Users -> Enabled, or Admin API
 * PUT /users/{id} with enabled=false). This fires the same generic USER/UPDATE
 * admin event as any other profile change, and AdminEvent only exposes the
 * user's state AFTER the update - there is no before/after diff available.
 * To emit a specific user-enabled/user-disabled event only when the enabled
 * flag actually CHANGED (not just its current value on every unrelated
 * update), we keep a small in-memory cache of the last known enabled state
 * per user, and only publish when it differs from the previous observation.
 * This cache is in-memory only and is lost on a Keycloak restart - after a
 * restart, the first update seen for a given user may emit a
 * user-enabled/user-disabled event even if the flag did not actually change
 * at that moment. Acceptable for a hobby-project scale deployment.
 */
public class RabbitMQEventListenerProvider implements EventListenerProvider {

    private static final Logger LOG = Logger.getLogger(RabbitMQEventListenerProvider.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final RabbitMQConnectionManager connectionManager;
    private final Map<String, Boolean> lastKnownEnabledState;
    private final KeycloakSession session;

    public RabbitMQEventListenerProvider(RabbitMQConnectionManager connectionManager,
                                          Map<String, Boolean> lastKnownEnabledState,
                                          KeycloakSession session) {
        this.connectionManager = connectionManager;
        this.lastKnownEnabledState = lastKnownEnabledState;
        this.session = session;
    }

    // ---------------------------------------------------------------------
    // User-initiated events (login, register, self-service actions)
    // ---------------------------------------------------------------------
    @Override
    public void onEvent(Event event) {
        if (event.getType() == null) {
            return;
        }

        switch (event.getType()) {
            case REGISTER:
                publishUserEvent(DefaultEventTypes.USER_CREATED, event.getRealmId(), event.getUserId());
                break;

            case DELETE_ACCOUNT:
                // User deleted THEIR OWN account via the Account Console
                publishUserEvent(DefaultEventTypes.USER_DELETED, event.getRealmId(), event.getUserId());
                break;

            case UPDATE_PROFILE:
            case UPDATE_EMAIL:
                // User changed THEIR OWN profile (Account Console or the
                // update-profile/update-email required actions)
                publishUserEvent(DefaultEventTypes.USER_UPDATED, event.getRealmId(), event.getUserId());
                break;

            // SEND_VERIFY_EMAIL is intentionally NOT handled here. Once the
            // built-in "Verify Email" required action is disabled in favor of
            // RabbitMQVerifyEmailRequiredAction (see that class), this event
            // never fires anyway, since the built-in flow that would trigger
            // it is disabled. See RabbitMQVerifyEmailRequiredAction for the
            // real, link-bearing replacement.

            default:
                // All other events (LOGIN, LOGOUT, REFRESH_TOKEN, etc.) are ignored -
                // add a case here if you need any of them in the future.
                break;
        }
    }

    // ---------------------------------------------------------------------
    // Admin-initiated actions (done via Admin Console or Admin API)
    // ---------------------------------------------------------------------
    @Override
    public void onEvent(AdminEvent event, boolean includeRepresentation) {
        if (event.getResourceType() == null || event.getOperationType() == null) {
            return;
        }

        ResourceType resourceType = event.getResourceType();
        OperationType operationType = event.getOperationType();
        String resourcePath = event.getResourcePath();

        if (resourceType == ResourceType.USER) {
            String userId = extractFirstPathSegment(resourcePath);
            String representation = event.getRepresentation();

            if (operationType == OperationType.CREATE) {
                publishUserEvent(DefaultEventTypes.USER_CREATED, event.getRealmId(), userId);
            } else if (operationType == OperationType.DELETE) {
                publishUserEvent(DefaultEventTypes.USER_DELETED, event.getRealmId(), userId);
                if (userId != null) {
                    lastKnownEnabledState.remove(userId);
                }
            } else if (operationType == OperationType.UPDATE) {
                publishUserEvent(DefaultEventTypes.USER_UPDATED, event.getRealmId(), userId);
                handlePossibleEnabledStateChange(event.getRealmId(), userId, representation);
            }
        }
        // Role-mapping and client changes are intentionally NOT published: roles
        // already reach the apps in the access token, so a mirrored role table
        // would be a second source of truth that disagrees with it.
    }

    // ---------------------------------------------------------------------
    // Helper methods
    // ---------------------------------------------------------------------

    /**
     * Publishes a user lifecycle event. The content is a compact object with
     * userId, email, username, fullName, locale and timeZone, resolved by
     * looking the user up in the session. For user-deleted the content is
     * just the userId, per the event contract.
     */
    private void publishUserEvent(String action, String realmId, String userId) {
        Map<String, Object> content = new LinkedHashMap<>();
        content.put("userId", userId);

        if (!DefaultEventTypes.USER_DELETED.equals(action) && userId != null && realmId != null) {
            RealmModel realm = null;
            UserModel user = null;
            try {
                realm = session.realms().getRealm(realmId);
                user = realm == null ? null : session.users().getUserById(realm, userId);
                if (user != null) {
                    putIfPresent(content, "email", user.getEmail());
                    putIfPresent(content, "username", user.getUsername());
                    putIfPresent(content, "fullName", RabbitMQUserContent.fullName(user));
                }
            } catch (Exception e) {
                LOG.errorf(e, "Failed to resolve user %s for action '%s'", userId, action);
                GlitchTipReporter.captureException(e, "event-listener.resolve-user", Map.of(
                        "realmName", resolveRealmName(realmId)
                ));
            }
            // Always filled, falling back to the realm / platform defaults.
            content.put("locale", RabbitMQUserContent.locale(realm, user));
            content.put("timeZone", RabbitMQUserContent.timeZone(user));
        }

        publish(action, realmId, content);
    }

    /**
     * Detects whether a USER/UPDATE admin event represents a change to the
     * user's "enabled" flag (i.e. a ban or unban), by comparing the current
     * value against the last value we observed for this user. Only publishes
     * a user.enabled/user.disabled event when the value actually changed.
     */
    private void handlePossibleEnabledStateChange(String realmId, String userId, String representationJson) {
        if (userId == null || representationJson == null) {
            return;
        }

        try {
            JsonNode node = MAPPER.readTree(representationJson);
            if (!node.hasNonNull("enabled")) {
                // Representation did not include the enabled field - nothing to compare.
                return;
            }

            boolean currentEnabled = node.get("enabled").asBoolean();
            Boolean previousEnabled = lastKnownEnabledState.put(userId, currentEnabled);

            boolean stateChanged = previousEnabled == null || !previousEnabled.equals(currentEnabled);
            if (stateChanged) {
                String action = currentEnabled ? DefaultEventTypes.USER_ENABLED : DefaultEventTypes.USER_DISABLED;
                publishUserEvent(action, realmId, userId);
            }
        } catch (Exception e) {
            LOG.errorf(e, "Failed to inspect 'enabled' field on user %s representation", userId);
            GlitchTipReporter.captureException(e, "event-listener.enabled-state-inspect", Map.of(
                    "realmName", resolveRealmName(realmId)
            ));
        }
    }

    /**
     * AdminEvent.getResourcePath() for the USER events we handle looks like
     * "users/{userId}"; the userId is the segment after the first slash.
     */
    private String extractFirstPathSegment(String resourcePath) {
        if (resourcePath == null || resourcePath.isBlank()) {
            return null;
        }
        String[] parts = resourcePath.split("/");
        return parts.length > 1 ? parts[1] : null;
    }

    /**
     * Resolves Keycloak's internal realm UUID to its human-readable name
     * (e.g. "my-realm"), so every message published by this project carries a
     * consistent "tenant" (the readable name) instead of the UUID. Falls back
     * to returning the UUID itself if the realm cannot be looked up (e.g. it
     * was deleted in the same transaction) so we never lose the information
     * entirely.
     */
    private String resolveRealmName(String realmId) {
        if (realmId == null) {
            return null;
        }
        try {
            RealmModel realm = session.realms().getRealm(realmId);
            return realm != null ? realm.getName() : realmId;
        } catch (Exception e) {
            LOG.errorf(e, "Failed to resolve realm name for realm id '%s'", realmId);
            GlitchTipReporter.captureException(e, "event-listener.resolve-realm", null);
            return realmId;
        }
    }

    private static void putIfPresent(Map<String, Object> content, String key, String value) {
        if (value != null && !value.isBlank()) {
            content.put(key, value);
        }
    }

    private void publish(String action, String realmId, Map<String, Object> content) {
        try {
            Map<String, Object> message = RabbitMQEventEnvelope.build(action, resolveRealmName(realmId));
            message.put("content", content);

            byte[] body = MAPPER.writeValueAsBytes(message);
            // User facts go to the identity exchange, never with an expiration.
            connectionManager.publish(
                    connectionManager.identityExchange(),
                    RabbitMQEventEnvelope.routingKey(message),
                    (String) message.get("id"),
                    null,
                    body);
        } catch (Exception e) {
            // Publishing an event must NEVER interrupt Keycloak's own action
            // (creating a user, deleting one, etc.) - so we swallow the
            // exception here and just log it.
            LOG.errorf(e, "Failed to build/publish event for action '%s'", action);
            GlitchTipReporter.captureException(e, "event-listener.publish", Map.of(
                    "action", action,
                    "realmName", resolveRealmName(realmId)
            ));
        }
    }

    @Override
    public void close() {
        // The connection is NOT closed here - it belongs to RabbitMQConnectionManagerHolder,
        // which is shared across all provider instances (see the Factory).
    }
}
