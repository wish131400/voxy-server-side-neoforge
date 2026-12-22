package dev.xantha.vss.networking.server.hints;

import dev.xantha.vss.networking.payloads.TerrainRegionS2CPayload;
import dev.xantha.vss.networking.payloads.TerrainHintS2CPayload.Point;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import net.minecraft.resources.ResourceLocation;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class TerrainRegionJobsTest {
    final TerrainRegionJobs jobs = new TerrainRegionJobs();
    final TerrainRegionJobs.Key key = new TerrainRegionJobs.Key(new Object(), -512, 512, 8, 8);
    final TerrainRegionJobs.Handle a = new TerrainRegionJobs.Handle(UUID.randomUUID(), 11);
    final TerrainRegionJobs.Handle b = new TerrainRegionJobs.Handle(UUID.randomUUID(), 22);
    final CompletableFuture<TerrainRegionS2CPayload> future = new CompletableFuture<>();
    @Test void subscribersShareWorkButNotCancellationOrRequestIdentity() {
        jobs.offer(a, null, key, 1, 0);
        jobs.offer(b, null, key, 1, 0);
        jobs.start(4, s -> fail("worker before ACK"));
        assertEquals(0, jobs.active());
        assertEquals(1, jobs.joins);
        assertTrue(jobs.flush((s,p) -> p.id() == 11 && p.status() == TerrainRegionS2CPayload.ACCEPTED));
        jobs.start(4, s -> future);
        assertEquals(1, jobs.active());
        jobs.cancel(a, null);
        var point = new Point(0, 61, 63, 1, null, ResourceLocation.parse("minecraft:plains"));
        future.complete(TerrainRegionS2CPayload.pack(0, Collections.nCopies(100, point)));
        jobs.harvest();
        assertEquals(0, jobs.active());
        assertTrue(jobs.flush((s,p) -> p.id() == 22 && p.status() == TerrainRegionS2CPayload.COMPLETE));
        jobs.offer(a, null, key, 2, 1);
        assertEquals(1, jobs.hits);
        assertTrue(jobs.flush((s,p) -> p.id() == 11 && p.status() == TerrainRegionS2CPayload.COMPLETE));
        jobs.reset();
        jobs.offer(a, null, key, 3, 2);
        assertFalse(jobs.flush((s,p) -> true));
    }
    @Test void lastCancellationRetainsSlotUntilExitAndDiscardsResult() {
        jobs.offer(a, null, key, 1, 0);
        jobs.start(1, s -> fail("worker before ACK"));
        assertTrue(jobs.flush((s,p) -> p.status() == TerrainRegionS2CPayload.ACCEPTED));
        jobs.start(1, s -> future);
        jobs.reset();
        assertEquals(1, jobs.active());
        assertEquals(1, jobs.cancelled);
        future.complete(null);
        jobs.harvest();
        assertEquals(0, jobs.active());
        assertEquals(0, jobs.completed);
        assertTrue(jobs.empty());
    }
    @Test void malformedAndFailedJobsAreRejected() {
        assertFalse(new TerrainRegionJobs.Key(key.world(), Integer.MIN_VALUE, 0, 64, 16).valid());
        assertFalse(new TerrainRegionJobs.Key(key.world(), 4, 0, 8, 8).valid());
        jobs.offer(a, null, null, 1, 0);
        jobs.offer(b, null, key, 1, 0);
        jobs.start(1, s -> fail("worker before ACK"));
        assertTrue(jobs.flush((s,p) -> p.status() == TerrainRegionS2CPayload.ACCEPTED));
        jobs.start(1, s -> CompletableFuture.failedFuture(new IllegalStateException()));
        jobs.harvest();
        for (int i=0;i<2;i++) assertTrue(jobs.flush((s,p) -> p.status() == TerrainRegionS2CPayload.REJECTED));
        assertTrue(jobs.empty());
    }

    @Test void busyControlsRespectPacketAndByteBudgets() {
        assertEquals(0, TerrainHintService.controlSlots(0, false, 1));
        assertEquals(1, TerrainHintService.controlSlots(1, false, 0));
        assertEquals(0, TerrainHintService.controlSlots(1, true, 0));
        assertEquals(1, TerrainHintService.controlSlots(1, true, 1));
        assertEquals(1, TerrainHintService.controlSlots(2, true, 1));
        assertEquals(4, TerrainHintService.controlSlots(64, true, 1));
        int cost = TerrainRegionS2CPayload.ack(11, true).wireBudget();
        assertFalse(TerrainHintService.controlCredit(cost - 1, cost, cost));
        assertFalse(TerrainHintService.controlCredit(cost, cost - 1, cost));
        assertTrue(TerrainHintService.controlCredit(cost, cost, cost));
    }

    @Test void fullWindowSkipsBlockedAckAndRetriesWithoutStartingWork() {
        var window = new dev.xantha.vss.networking.server.sending.PlayerSendWindow();
        var release = window.acquire(512 * 1024);
        assertNotNull(release);
        jobs.offer(a, null, key, 1, 0);
        jobs.offer(b, null, null, 1, 0);
        jobs.start(1, s -> fail("worker before ACK"));
        jobs.flushControls(0, (s,p) -> fail("no slots"));
        assertEquals(2, jobs.blockedSlots);
        jobs.flushControls(1, (s,p) -> s.handle.equals(a) ? window.hasRoom(p.wireBudget())
                : p.status() == TerrainRegionS2CPayload.REJECTED);
        assertEquals(1, jobs.rejected);
        assertEquals(0, jobs.accepted);
        jobs.start(1, s -> fail("worker after blocked ACK"));
        release.run();
        jobs.flushControls(1, (s,p) -> window.hasRoom(p.wireBudget()));
        jobs.flushControls(1, (s,p) -> fail("duplicate ACK"));
        assertEquals(1, jobs.accepted);
        jobs.start(1, s -> future);
        assertEquals(1, jobs.active());
    }

    @Test void completedAndCachedResultsNeverUseControlSlots() {
        jobs.offer(a, null, key, 1, 0);
        jobs.start(1, s -> fail("worker before ACK"));
        assertFalse(jobs.flushResult((s,p) -> fail("ACK in result lane")));
        jobs.flushControls(1, (s,p) -> true);
        jobs.start(1, s -> future);
        var point = new Point(0, 61, 63, 1, null, ResourceLocation.parse("minecraft:plains"));
        future.complete(TerrainRegionS2CPayload.pack(0, Collections.nCopies(100, point)));
        jobs.harvest();
        jobs.offer(b, null, null, 2, 0);
        jobs.flushControls(1, (s,p) -> {
            assertEquals(TerrainRegionS2CPayload.REJECTED, p.status());
            return true;
        });
        jobs.realBacklog();
        assertEquals(1, jobs.blockedRealTicks);
        assertEquals(0, jobs.delivered);
        assertTrue(jobs.flushResult((s,p) -> p.status() == TerrainRegionS2CPayload.COMPLETE));
        jobs.offer(b, null, key, 3, 0);
        jobs.flushControls(1, (s,p) -> fail("cache hit in control lane"));
        jobs.cancel(b, null);
        assertEquals(1, jobs.cancelReady);
    }

    @Test void cancellationStagesCountTicketsOnceEvenForSharedJobs() {
        jobs.offer(a, null, key, 1, 0);
        jobs.cancel(a, null);
        jobs.cancel(a, null);
        jobs.offer(a, null, key, 2, 0);
        jobs.offer(b, null, key, 2, 0);
        jobs.start(1, s -> fail("worker before ACK"));
        jobs.cancel(b, null);
        jobs.flushControls(1, (s,p) -> true);
        jobs.cancel(a, null);
        assertEquals(1, jobs.cancelWaiting);
        assertEquals(1, jobs.cancelAdmitted);
        assertEquals(1, jobs.cancelAcked);
        assertEquals(2, jobs.cancelled);
        assertTrue(jobs.diagnostics().contains("regionControl=S23"));
    }

    @Test void persistentRealBacklogRejectsWithoutSamplingAndRecovers() {
        jobs.offer(a, null, key, 1, 0);
        jobs.start(1, s -> fail());
        jobs.flushControls(1, (s,p) -> true);
        jobs.afterReal(false, s -> true);
        jobs.start(1, s -> fail("ACK alone cannot start work"));
        jobs.afterReal(false, s -> true);
        jobs.offer(b, null, key, 2, 0);
        jobs.checkDelivery(s -> true, s -> true);
        jobs.flushControls(2, (s,p) -> p.status() == TerrainRegionS2CPayload.REJECTED);
        assertEquals(2, jobs.deniedBacklog);
        assertEquals(2, jobs.rejected);
        assertEquals(0, jobs.started);
        jobs.afterReal(true, s -> true);
        jobs.offer(a, null, key, 3, 0);
        jobs.start(1, s -> fail());
        jobs.flushControls(1, (s,p) -> p.status() == TerrainRegionS2CPayload.ACCEPTED);
        jobs.afterReal(true, s -> true);
        jobs.start(1, s -> future);
        assertEquals(1, jobs.started);
    }

    @Test void insufficientResultCreditBeforeOrAfterRealSendsNeverStartsWorker() {
        jobs.offer(a, null, key, 1, 0);
        jobs.offer(b, null, key, 1, 0);
        jobs.start(1, s -> fail());
        int ack = TerrainRegionS2CPayload.ack(11, true).wireBudget();
        jobs.checkDelivery(s -> TerrainHintService.spare(Long.MAX_VALUE,
                s.handle.equals(a) ? ack : Long.MAX_VALUE, TerrainHintService.resultCost(s) + ack, 0, 0), s -> true);
        jobs.flushControls(2, (s,p) -> true);
        assertEquals(1, jobs.rejected);
        assertEquals(1, jobs.accepted);
        jobs.afterReal(true, s -> false);
        jobs.start(1, s -> fail("real traffic consumed the remaining credit"));
        jobs.flushControls(1, (s,p) -> p.status() == TerrainRegionS2CPayload.REJECTED);
        assertEquals(2, jobs.deniedBudget);
        assertEquals(2, jobs.rejected);
        assertTrue(jobs.empty());
    }

    @Test void blockedSubscriberDoesNotCancelDeliverableSharedWork() {
        jobs.offer(a, null, key, 1, 0);
        jobs.offer(b, null, key, 1, 0);
        jobs.start(1, s -> fail());
        jobs.checkDelivery(s -> true, s -> s.handle.equals(b));
        jobs.flushControls(2, (s,p) -> true);
        jobs.afterReal(true, s -> true);
        jobs.start(1, s -> { assertEquals(b, s.handle); return future; });
        assertEquals(1, jobs.deniedConnection);
        assertEquals(1, jobs.rejected);
        assertEquals(1, jobs.active());
        assertEquals(0, jobs.cancelled);
    }
}
