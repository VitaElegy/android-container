package com.elegy.container.core;

import android.app.PendingIntent;
import android.os.Binder;
import java.util.UUID;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(manifest = Config.NONE, sdk = 34)
public class BroadcastTicketsTest {
    @Test public void existingRecordKeepsItsExtrasUntilUpdatedAndCancelInvalidatesInflightDelivery() {
        var tickets = new BroadcastTickets();
        var sender = new Binder();
        String token = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        tickets.register(sender, token, "Receiver", false, 0);
        tickets.register(sender, other, "Receiver", false, PendingIntent.FLAG_NO_CREATE);
        var original = tickets.verify(token, "Receiver", false, sender);
        assertThrows(SecurityException.class, () -> tickets.verify(other, "Receiver", false, sender));
        assertThrows(SecurityException.class, () -> tickets.verify(token, "Receiver", false, null));
        assertThrows(SecurityException.class, () -> tickets.verify(token, "Other", false, sender));
        assertThrows(SecurityException.class, () -> tickets.verify(token, "Receiver", true, sender));
        tickets.register(sender, other, "Receiver", false, PendingIntent.FLAG_UPDATE_CURRENT);
        assertTrue(original.revoked);
        var updated = tickets.verify(other, "Receiver", false, sender);
        tickets.revoke(sender);
        assertThrows(SecurityException.class, () -> tickets.dispatched(updated));
        assertThrows(SecurityException.class, () -> tickets.verify(other, "Receiver", false, sender));
    }

    @Test public void oneShotSurvivesSystemConsumptionExactlyOnceAndHonorsExplicitRevocation() {
        var tickets = new BroadcastTickets();
        var sender = new Binder();
        String token = UUID.randomUUID().toString();
        tickets.register(sender, token, "Receiver", false, PendingIntent.FLAG_ONE_SHOT);
        var grant = tickets.verify(token, "Receiver", false, null);
        tickets.dispatched(grant);
        assertThrows(SecurityException.class, () -> tickets.dispatched(grant));
        assertThrows(SecurityException.class, () -> tickets.verify(token, "Receiver", false, null));
        tickets.register(sender, token, "Receiver", false, PendingIntent.FLAG_ONE_SHOT);
        tickets.revoke(sender);
        assertThrows(SecurityException.class, () -> tickets.verify(token, "Receiver", false, null));
    }
}
