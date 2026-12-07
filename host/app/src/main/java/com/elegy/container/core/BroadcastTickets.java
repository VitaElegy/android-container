package com.elegy.container.core;

import android.app.PendingIntent;
import android.os.IBinder;
import java.util.HashMap;
import java.util.Map;

/** One published APK's actual AMS broadcast records. Access under the registry state lock. */
final class BroadcastTickets {
    static final class Grant {
        final IBinder sender;
        final String token;
        final String receiver;
        final boolean implicit;
        final boolean once;
        boolean revoked;

        Grant(IBinder sender, String token, String receiver, boolean implicit, int flags) {
            this.sender = sender;
            this.token = token;
            this.receiver = receiver;
            this.implicit = implicit;
            this.once = (flags & PendingIntent.FLAG_ONE_SHOT) != 0;
        }
    }

    private final Map<IBinder, Grant> senders = new HashMap<>();
    private final Map<String, Grant> tokens = new HashMap<>();

    void register(IBinder sender, String token, String receiver, boolean implicit, int flags) {
        if (sender == null || token == null || token.length() != 36) throw denied();
        Grant existing = senders.get(sender);
        // AMS retained the first intent's extras when looking up an existing identity.
        if (existing != null && (flags & PendingIntent.FLAG_UPDATE_CURRENT) == 0) return;
        if (existing == null && (flags & PendingIntent.FLAG_NO_CREATE) != 0
                && (flags & PendingIntent.FLAG_UPDATE_CURRENT) == 0) return;
        if (tokens.containsKey(token)) throw denied();
        if (existing == null && tokens.size() >= 4096) throw new IllegalStateException("ERR_BUSY:process");
        revoke(sender);
        Grant grant = new Grant(sender, token, receiver, implicit, flags);
        senders.put(sender, grant);
        tokens.put(token, grant);
    }

    Grant verify(String token, String receiver, boolean implicit, IBinder active) {
        Grant grant = tokens.get(token);
        if (grant == null || grant.revoked || !grant.receiver.equals(receiver) || grant.implicit != implicit
                || (!grant.once && !grant.sender.equals(active))) throw denied();
        return grant;
    }

    void dispatched(Grant grant) {
        if (tokens.get(grant.token) != grant) throw denied();
        if (grant.once) {
            tokens.remove(grant.token);
            senders.remove(grant.sender);
        }
    }

    void revoke(IBinder sender) {
        Grant old = senders.remove(sender);
        if (old != null) {
            old.revoked = true;
            tokens.remove(old.token);
        }
    }

    private static SecurityException denied() {
        return new SecurityException("ERR_DENIED:reservation");
    }
}
