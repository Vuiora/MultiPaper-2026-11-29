// SPDX-License-Identifier: MIT
package puregero.multipaper.server;

import io.netty.buffer.Unpooled;
import io.netty.channel.embedded.EmbeddedChannel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import puregero.multipaper.mastermessagingprotocol.ChunkKey;
import puregero.multipaper.mastermessagingprotocol.ExtendedByteBuf;
import puregero.multipaper.mastermessagingprotocol.messages.masterbound.*;
import puregero.multipaper.mastermessagingprotocol.messages.serverbound.ServerBoundMessage;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class ChunkPlacementTest {
    private final AtomicLong now = new AtomicLong();
    private final ChunkPlacement policy = new ChunkPlacement("slow=1,medium=2,fast=3", now::get);
    private final ChunkKey key = new ChunkKey("heat-test", -4, 7);
    private final Backend slow = new Backend("slow");
    private final Backend fast = new Backend("fast");

    private static final class Backend extends ServerConnection {
        final String id;
        int penalty;
        @Override boolean canMigrate() { return true; }
        @Override int loadPenalty() { return penalty; }
        final ArrayDeque<Runnable> timers = new ArrayDeque<>();

        Backend(String id) {
            super(null);
            this.id = id;
        }

        @Override public String getBungeeCordName() { return id; }
        @Override public boolean isOnline() { return true; }
        @Override public void send(ServerBoundMessage message) { }
        @Override void scheduleClaim(Runnable claim) { timers.add(claim); }
    }

    @AfterEach
    void cleanup() {
        ChunkSubscriptionManager.unsubscribeAndUnlockAll(slow);
        ChunkSubscriptionManager.unsubscribeAndUnlockAll(fast);
    }

    private void sample(int count) {
        for (int i = 0; i < count; i++) policy.sample(key);
    }

    private void request(Backend server) {
        server.requestChunk(new LockChunkMessage(key.world, key.x, key.z), policy);
    }

    private ServerConnection owner() {
        return ChunkSubscriptionManager.getOwner(key.world, key.x, key.z);
    }

    @Test
    void decaysByWorldAndChunk() {
        sample(4);
        assertEquals(1, policy.activityTier(key));
        sample(1);
        assertEquals(2, policy.activityTier(key));
        sample(25);
        assertEquals(3, policy.activityTier(key));
        assertEquals(1, policy.activityTier(new ChunkKey("other", key.x, key.z)));
        assertEquals(1, policy.activityTier(new ChunkKey(key.world, key.x + 1, key.z)));
        now.set(TimeUnit.MINUTES.toNanos(1));
        assertEquals(2, policy.activityTier(key));
        now.set(TimeUnit.MINUTES.toNanos(3));
        assertEquals(1, policy.activityTier(key));
    }

    @Test
    void hotPeerWinsRaceAndFallbackWaitsForSave() {
        sample(30);
        ChunkSubscriptionManager.subscribe(fast, key.world, key.x, key.z);
        request(slow);
        assertNull(owner());
        request(fast);
        slow.timers.remove().run();
        assertSame(fast, owner());
        ChunkLockManager.lockUntilWrite(fast, key.world, key.x, key.z);
        fast.handle(new UnlockChunkMessage(key.world, key.x, key.z));
        assertSame(fast, owner());
        ChunkLockManager.cancelPendingWrite(fast, key.world, key.x, key.z);
        assertSame(slow, owner());
    }

    @Test
    void staleTimerCannotResurrectCancelledClaim() {
        ChunkSubscriptionManager.subscribe(slow, key.world, key.x, key.z);
        request(fast);
        request(fast);
        assertEquals(1, fast.timers.size());
        fast.handle(new UnlockChunkMessage(key.world, key.x, key.z));
        request(fast);
        fast.timers.remove().run();
        assertNull(owner());
        fast.timers.remove().run();
        assertSame(fast, owner());
        request(slow);
        assertSame(fast, owner());
    }

    @Test
    void disconnectCancelsClaim() {
        ChunkSubscriptionManager.subscribe(slow, key.world, key.x, key.z);
        EmbeddedChannel channel = new EmbeddedChannel(fast);
        request(fast);
        channel.finishAndReleaseAll();
        fast.timers.remove().run();
        assertNull(owner());
    }

    @Test
    void ordersOnlyWaitingCandidatesAndPreservesTies() {
        var medium = new Backend("medium");
        var unknown = new Backend("unknown");
        var queue = new ArrayList<ServerConnection>(List.of(fast, medium, slow, unknown));
        policy.promote(key, queue);
        assertEquals(List.of(slow, fast, medium, unknown), queue);
        sample(5);
        policy.promote(key, queue);
        assertSame(medium, queue.getFirst());
        sample(25);
        policy.promote(key, queue);
        assertSame(fast, queue.getFirst());
        new ChunkPlacement("", now::get).promote(key, queue);
        assertSame(fast, queue.getFirst());
    }

    @Test
    void longTermHeatSurvivesRestartAndDecaysDuringDowntime(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws java.io.IOException {
        var file = dir.resolve("history.bin");
        sample(3600);
        policy.save(file, 100);
        var restored = new ChunkPlacement("fast=3", now::get);
        restored.restore(file, 100 + TimeUnit.DAYS.toMillis(1));
        assertEquals(3, restored.activityTier(key));
        now.set(TimeUnit.DAYS.toNanos(1));
        assertEquals(2, restored.activityTier(key));
        now.set(TimeUnit.DAYS.toNanos(4));
        assertEquals(1, restored.activityTier(key));
        restored.save(file, 200);
        sample(30);
        java.nio.file.Files.write(file, new byte[]{1, 2});
        assertThrows(java.io.IOException.class, () -> policy.restore(file, 200));
        assertEquals(3, policy.activityTier(key));
    }

    @Test
    void overloadedFastBackendYieldsOnlyToSubscribedCandidates() {
        sample(30);
        List<ServerConnection> queue = List.of(fast, slow);
        assertNull(policy.preferredPeer(key, queue, queue));
        fast.penalty = ChunkPlacement.penalty(52, 19);
        assertNull(policy.preferredPeer(key, queue, List.of(fast)));
        assertSame(slow, policy.preferredPeer(key, queue, queue));
        fast.penalty = ChunkPlacement.penalty(10, 15);
        var order = new ArrayList<>(queue);
        policy.promote(key, order);
        assertSame(slow, order.getFirst());
        fast.penalty = ChunkPlacement.penalty(12, 20);
        policy.promote(key, order);
        assertSame(fast, order.getFirst());
    }

    @Test
    void rejectsInvalidTiersAndDuplicateNames() {
        for (String config : List.of("a=4", "a=1,a=3", "=2", "a=1,")) {
            assertThrows(IllegalArgumentException.class, () -> new ChunkPlacement(config, now::get));
        }
    }

    @Test
    void roundTripsSampleThroughProtocol() {
        var protocol = new MasterBoundProtocol();
        var message = new PlayerChunkSampleMessage(key.world, key.x, key.z);
        var buffer = new ExtendedByteBuf(Unpooled.buffer());
        try {
            message.write(buffer);
            int id = protocol.getMessageId(message);
            assertEquals(46, id);
            var decoded = assertInstanceOf(PlayerChunkSampleMessage.class, protocol.getDeserializer(id).apply(buffer));
            assertEquals(key, new ChunkKey(decoded.world, decoded.cx, decoded.cz));
            assertFalse(buffer.isReadable());
        } finally {
            buffer.release();
        }
    }
}
