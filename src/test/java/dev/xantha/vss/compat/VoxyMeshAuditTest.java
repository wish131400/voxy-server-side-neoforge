package dev.xantha.vss.compat;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class VoxyMeshAuditTest {
    @Test void causesAndNativeEvidenceBelongToCommittedConsumerOnly() {
        var first = new VoxyMeshAudit(); var second = new VoxyMeshAudit();
        var f = new VoxyMeshAudit.Faces(0, first);
        var before = VoxyMeshAudit.metrics();
        first.mark(0, VoxyMeshAudit.PREDICTION);
        first.mark(0, VoxyMeshAudit.HORIZON);
        f.record(0, null); f.complete = true;
        assertEquals(3, first.commit(0, f));
        assertEquals(0, second.commit(0, f));
        first.neighbor(0, 0, null);
        first.neighbor(0, 0, new VoxyRenderAccess.Voxels(null, 12));
        second.neighbor(0, 0, null);
        assertEquals(VoxyMeshAudit.NEIGHBOR, first.commit(0, null));
        first.neighbor(0, 0, null);
        var after = VoxyMeshAudit.metrics();
        assertEquals(1, after.get("faceSame") - before.get("faceSame"));
        assertEquals(1, after.get("faceDifferent") - before.get("faceDifferent"));
        assertEquals(2, after.get("faceUnknown") - before.get("faceUnknown"));
    }
    @Test void shortReplacementOutcomesAreDisjoint() {
        var before = VoxyMeshAudit.metrics();
        VoxyMeshAudit.replaced(0, true, VoxyMeshAudit.HORIZON);
        VoxyMeshAudit.replaced(0, false, VoxyMeshAudit.NEIGHBOR | VoxyMeshAudit.REAL);
        var after = VoxyMeshAudit.metrics();
        for (String key : new String[]{"shortClear", "shortGeometry", "shortHorizon", "shortMixed"})
            assertEquals(1, after.get(key) - before.get(key));
    }
}
