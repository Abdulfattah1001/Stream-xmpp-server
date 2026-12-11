package streammessenger.session;

import org.slf4j.LoggerFactory;

import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.logging.Logger;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Central registry for all active sessions.
 * <p>
 * Index structure:
 * <p>
 *   PRIMARY:   uid → Session
 *              One entry per TCP connection, from accept() to socket close.
 * <p>
 *   SECONDARY: contactId → Set<uid>
 *              One contactId can map to MULTIPLE uids (multiple resources).
 *              e.g. alice@domain logged in on phone AND laptop simultaneously.
 * <p>
 * This fixes the original code's broken single-uid-per-contact model.
 */
public final class SessionRegistry {

    private static final Logger logger = Logger.getLogger(SessionRegistry.class.getName());
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(SessionRegistry.class);

    private final ConcurrentHashMap<String, Session> bySessionId = new ConcurrentHashMap<>();

    // userId → Set of sessionIds (secondary index, supports multiple resources)
    private final ConcurrentHashMap<String, Set<String>> contactIdsToSessionIds =
            new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Set<String>> userIdsToSessionIds = new ConcurrentHashMap<>();

    private final ConcurrentHashMap<String, Set<Session>> byUserIds = new ConcurrentHashMap<>();

    // contactUid -> watcher sessions (who to notify when contactUid's presence/profile changes)
    //private final ConcurrentHashMap<String, Set<Session>> interest = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<String>> interest = new ConcurrentHashMap<>();

    // sessionId -> contacts (what contactUids this session is currently watching)
    private final ConcurrentHashMap<String, Set<String>> watching = new ConcurrentHashMap<>();

    private static final SessionRegistry INSTANCE = new SessionRegistry();

    private SessionRegistry() {}

    public static SessionRegistry getInstance() {
        return INSTANCE;
    }

    // =========================================================================
    // Registration
    // =========================================================================

    /**
     * Registers a new session immediately when a TCP connection is accepted.
     * At this point the session has no contactId - just a sessionId.
     */
    public void register(Session session) {
        bySessionId.put(session.getSessionId(), session);
    }




    /**
     * Binds a userId to a session after successful authentication.
     * <p>
     * Supports multiple resources: Alice can log in from phone AND laptop.
     * Both sessions get added to the Set for alice@domain.
     * <p>
     * If the same sessionId is already bound (re-auth on same connection),
     * this is idempotent.
     */
    public void bindAuthenticatedSession(String contactId, Session session) {
        logger.info("Old bindAuthentication called");
        contactIdsToSessionIds.compute(contactId, (k, existingUids) -> {

            Set<String> sessionIds = existingUids != null
                    ? existingUids
                    : ConcurrentHashMap.newKeySet();

            sessionIds.add(session.getSessionId()); // Adds the new session to it
            return sessionIds;
        });
        String userId = session.getUid();
        if (userId != null) {
            userIdsToSessionIds.compute(userId, (k, existingUids) -> {
                Set<String> sessionIds = existingUids != null ? existingUids : ConcurrentHashMap.newKeySet();
                sessionIds.add(session.getSessionId());
                return sessionIds;
            });

            byUserIds.compute(userId, (k, set) -> {if(set == null)  set = ConcurrentHashMap.newKeySet();set.add(session);return set; });
        }

        logger.info("Session bound: contactId=" + contactId
                + " sessionId=" + session.getSessionId()
                + " totalResourcesForContact=" + contactIdsToSessionIds.get(contactId).size());
    }

    public void bindAuthenticatedSession(String contactId, Session session, Set<String> contacts) {
        logger.info("New bindAuthentication called");
        contactIdsToSessionIds.compute(contactId, (k, existingUids) -> {
            Set<String> sessionIds = existingUids != null
                    ? existingUids
                    : ConcurrentHashMap.newKeySet();
            sessionIds.add(session.getSessionId());
            return sessionIds;
        });

        String userId = session.getUid();

        if (userId != null) {
            userIdsToSessionIds.compute(userId, (k, existingUids) -> {
                Set<String> sessionIds = existingUids != null ? existingUids : ConcurrentHashMap.newKeySet();
                sessionIds.add(session.getSessionId());
                return sessionIds;
            });

            byUserIds.compute(userId, (k, set) -> {if(set == null)  set = ConcurrentHashMap.newKeySet();set.add(session);return set; });
        }

        if (contacts == null) {
            logger.info("A resumption, re-linking existing watchers and interests for: " + userId);

            // Grab the existing watch list from memory (keyed by userId, so it survived!)
            Set<String> watchedContacts = watching.get(userId);

            if (watchedContacts != null) {
                // Re-register this new session instance into the interest map for each contact
                for (String targetUid : watchedContacts) {
                    //interest.computeIfAbsent(targetUid, k -> ConcurrentHashMap.newKeySet()).add(session);
                    interest.computeIfAbsent(targetUid, k -> ConcurrentHashMap.newKeySet()).add(userId);
                }
                logger.info("Re-linked " + watchedContacts.size() + " watched contacts for resumed session.");
            } else {
                // Fallback safety net if memory was somehow evicted
                watching.put(userId, ConcurrentHashMap.newKeySet());
            }

        } else{
            logger.info("WATCHER INITIAL SET FOR USER "+session.getUid() +" IS "+contacts.size());
            register(session, contacts);
            session.setReady(true);
            Set<String> w = ConcurrentHashMap.newKeySet();
            w.addAll(contacts);
            //watching.put(session.getSessionId(), w);
            watching.put(session.getSessionId(), w);
            watching.put(session.getUid(), w);
        }

        logger.info("Session bound: contactId=" + contactId
                + " sessionId=" + session.getSessionId()
                + " totalResourcesForContact=" + contactIdsToSessionIds.get(contactId).size());
    }

    public List<Session> activeSessions(String uid) {
        return byUserIds.getOrDefault(uid, Set.of()).stream()
                .filter(s -> s.isReady() && s.isClientActive())
                .toList();
    }

    public Optional<Session> bestReadySession(String uid) {
        return byUserIds.getOrDefault(uid, Set.of()).stream()
                .filter(Session::isReady)
                .max(Comparator.comparingLong(Session::getLastActivity));
    }


    private void registerLegacy(Session session, Set<String> contacts) {
        if(contacts.size() < 20_000) {
            Set<String> snapshot = Set.copyOf(contacts);
            for(String s : snapshot) {
                addInterest(session, s);
            }
        }
    }


    public void register(Session s, Set<String> contacts) {
        String watcherUid = s.getUid();
        for (String targetUid : contacts) {
            interest.computeIfAbsent(targetUid, k -> ConcurrentHashMap.newKeySet()).add(watcherUid);
        }
    }

    /**
     * What this session hears about: these people's presence, profile and statuses. Called each time the app comes
     * alive, because a resumed stream after a server restart has no list in memory, and contacts change.
     */
    public void watch(Session s, Set<String> contacts) {
        register(s, contacts);
        Set<String> w = ConcurrentHashMap.newKeySet();
        w.addAll(contacts);
        watching.put(s.getSessionId(), w);
        watching.put(s.getUid(), w);
    }

    public List<Session> readySessions(String uid) {
        return byUserIds.getOrDefault(uid, Set.of()).stream()
                .filter(Session::isReady)
                .toList();
    }

    public void addInterest(Session s, String uid){
        interest.compute(uid, (k, set) ->  {
            if(set == null) { set = new HashSet<>(); }
            set.add(s.getUid());
            return set;
        });
        //watching.computeIfAbsent(s.getSessionId(), k -> ConcurrentHashMap.newKeySet()).add(uid);
        watching.computeIfAbsent(s.getUid(), k -> ConcurrentHashMap.newKeySet()).add(uid);
    }

    public boolean isContactOf(String ownerUid, String viewerUid) {
        return watchedBy(bestReadySession(viewerUid).orElse(null)).contains(ownerUid);
    }

    // Additional helpers for presence probes & group routing
    public Set<String> watchedBy(Session s) {
        return watching.getOrDefault(s.getSessionId(), Set.of());
    }

    /**
     * Gets the Set of Session of users who are interested
     * in the userId activities [PROFILE CHANGE, STATUS UPDATES, BLOG UPDATES E.T.C]
     * @param userId The ID of the user in question
     * @return The Set of those online sessions who are interested
     */
    public Set<Session> interestedInLegacy(String userId) {
        //return interest.getOrDefault(userId, Set.of());
        return null;
    }

    public Set<Session> interestedIn(String targetUid) {
        Set<String> watcherUids = interest.get(targetUid);
        if (watcherUids == null || watcherUids.isEmpty()) {
            return Collections.emptySet();
        }

        Set<Session> liveWatcherSessions = ConcurrentHashMap.newKeySet();

        for (String watcherUid : watcherUids) {
            // Resolve the live sessions for this watcher right now
            List<Session> sessions = readySessions(watcherUid);
            if (sessions != null && !sessions.isEmpty()) {
                liveWatcherSessions.addAll(sessions);
            }
        }

        return liveWatcherSessions;
    }

    public Set<Session> sessionsOf(String userId) {
        return byUserIds.getOrDefault(userId, Set.of());
    }

    // =========================================================================
    // Removal
    // =========================================================================

    /**
     * Removes a session from both indexes.
     * Safe to call multiple times.
     */
    public void remove(Session session) {
        removeBySessionId(session.getSessionId(), session.getContactId());
    }

    public void removeBySessionId(String sessionId, String contactId) {
        bySessionId.remove(sessionId);

        if (contactId != null) {
            contactIdsToSessionIds.computeIfPresent(contactId, (k, uids) -> {
                uids.remove(sessionId);
                // If no more resources for this contact, remove the entry entirely
                return uids.isEmpty() ? null : uids;
            });
        }

        logger.fine("Removed session sessionId=" + sessionId);
    }

    // =========================================================================
    // Lookup
    // =========================================================================

    public Optional<Session> getBySessionId(String sessionId) {
        return Optional.ofNullable(bySessionId.get(sessionId));
    }

    /**
     * Returns ONE session for a contactId.
     * <p>
     * When a user has multiple resources (phone + laptop), this returns
     * the one with the highest priority, or the most recently active one.
     * <p>
     * Used by MessageHandler when routing to a bare JID (no resource specified).
     */
    public Optional<Session> getByContactId(String contactId) {
        Set<String> uids = contactIdsToSessionIds.get(contactId);
        if (uids == null || uids.isEmpty()) return Optional.empty();

        // Pick the most recently active session among all resources
        return uids.stream()
                .map(bySessionId::get)
                .filter(Objects::nonNull)
                .filter(Session::isAuthenticated)
                .max(Comparator.comparingLong(Session::getLastActivity));
    }

    /**
     * Returns ALL sessions for a contactId (all resources/devices).
     * <p>
     * Used by:
     *  - RosterManager: push roster updates to all of user's devices
     *  - PresenceHandler: send presence to all resources
     *  - StreamManagement: find the right session to resume
     * <p>
     * This is the method that was MISSING from the original code
     * and caused issues in RosterManager and SubscriptionHandler.
     */
    public List<Session> getSessionsByContactId(String contactId) {
        Set<String> uids = contactIdsToSessionIds.get(contactId);
        if (uids == null || uids.isEmpty()) return Collections.emptyList();

        return uids.stream()
                .map(bySessionId::get)
                .filter(Objects::nonNull)
                .filter(Session::isAuthenticated)
                .collect(Collectors.toList());
    }


    public List<Session> getSessionsByUserId(String userId) {
        Set<String> sessionIds = userIdsToSessionIds.get(userId);
        if (sessionIds == null || sessionIds.isEmpty()) return Collections.emptyList();

        return sessionIds.stream()
                .map(bySessionId::get)
                .filter(Objects::nonNull)
                .filter(Session::isAuthenticated)
                .collect(Collectors.toList());
    }

    /**
     * Returns ONE active session matching the given userId (uid).
     * Picks the most recently active session if user has multiple active connections.
     */
    public Optional<Session> getByUserId(String userId) {
        if (userId == null || userId.isBlank()) return Optional.empty();

        return bySessionId.values().stream()
                .filter(Session::isAuthenticated)
                .filter(session -> userId.equalsIgnoreCase(session.getUid()))
                .max(Comparator.comparingLong(Session::getLastActivity)); // Fetch the recent one among the sessions
    }

    /**
     * Returns ALL active sessions for a given userId (uid).
     */
    public List<Session> getSessionsByUserIdLegacy(String userId) {
        if (userId == null || userId.isBlank()) return Collections.emptyList();

        return bySessionId.values().stream()
                .filter(Session::isAuthenticated)
                .filter(session -> userId.equalsIgnoreCase(session.getUid()))
                .collect(Collectors.toList());
    }

    /**
     * Returns the specific session for a full JID (user@domain/resource).
     * Used when routing to a specific resource.
     */
    public Optional<Session> getByFullJid(String fullJid) {
        if (!fullJid.contains("/")) {
            return getByContactId(fullJid); // bare JID fallback
        }

        String contactId = fullJid.substring(0, fullJid.indexOf('/'));
        String resource = fullJid.substring(fullJid.indexOf('/') + 1);

        return getSessionsByContactId(contactId).stream()
                .filter(s -> resource.equals(s.getResource()))
                .findFirst();
    }

    /**
     * Returns all sessions (all users, all resources).
     * Used by: SessionReaper, PresenceHandler broadcast, shutdown.
     */
    public Collection<Session> getAllSessions() {
        return Collections.unmodifiableCollection(bySessionId.values());
    }

    /**
     * Returns true if a contactId has at least one authenticated session.
     */
    public boolean isOnline(String contactId) {
        return getByContactId(contactId).isPresent();
    }

    public int size() {
        return bySessionId.size();
    }

    /**
     * Backward-compatible raw map access.
     * Prefer typed methods above for new code.
     */
    public ConcurrentHashMap<String, Session> getRawMap() {
        return bySessionId;
    }

}