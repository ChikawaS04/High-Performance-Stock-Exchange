package integration;

import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import model.Side;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static integration.ReporterHarness.await;
import static integration.StageVenue.*;
import static org.junit.jupiter.api.Assertions.*;

/** Who gets a copy of a firm's raw FIX (P24-7a-2, D9), over real sockets. */
@RequiresTestDatabase
class FixCopyVenueTest {

    @TempDir
    Path root;

    private StageVenue v;

    @AfterEach
    void stop() throws Exception {
        if (v != null) v.close();
    }

    private static List<JsonNode> fix(StageVenue.Client c) {
        return c.seen.stream().filter(f -> "FIX".equals(f.path("type").asText())).toList();
    }

    @Test
    void theFirmsSignedInAdminsGetACopyAndNobodyElse() throws Exception {
        v = new StageVenue(root, true);
        long firm = v.firm("Alpha", "a@alpha.test");
        long other = v.firm("Beta", "b@beta.test");
        long bot = v.trader(firm, "t@alpha.test", "TRADER");
        long second = v.trader(firm, "second@alpha.test", "FIRM_ADMIN");
        v.deposit(firm, 100L * PX, 0L);
        StageVenue.Client admin = v.session("a@alpha.test");
        StageVenue.Client tab = v.session("a@alpha.test");
        StageVenue.Client trader = v.session("t@alpha.test");
        StageVenue.Client adminKey = v.key(firm, second);
        StageVenue.Client foreign = v.session("b@beta.test");

        trader.rest(Side.BUY, PX, 1L, "");
        await("two copies", () -> fix(admin).size() == 1 && fix(tab).size() == 1);
        JsonNode sent = fix(trader).get(0);
        JsonNode copy = fix(admin).get(0);
        assertFalse(sent.has("traderId"), "the sender's own frame is as before");
        assertEquals(bot, copy.path("traderId").asLong());
        assertEquals(sent.path("raw"), copy.path("raw"));
        assertEquals(sent.path("timestamp"), copy.path("timestamp"));
        assertEquals(1L, copy.path("seqNum").asLong());

        admin.rest(Side.BUY, PX, 1L, "");
        await("the admin's other tab", () -> fix(tab).size() == 2);
        assertEquals(2, fix(admin).size(), "its own echo and no copy of it");
        assertEquals(2L, fix(admin).get(1).path("seqNum").asLong());
        assertFalse(fix(admin).get(1).has("traderId"));
        assertEquals(1, fix(trader).size());
        assertEquals(0, fix(adminKey).size(), "never an API key");
        assertEquals(0, fix(foreign).size());

        // F6: a demotion ends the channel, so it gets nothing more; its next one is an ordinary trader's.
        v.admin(200, "traders/" + second + "/role", "{\"role\":\"TRADER\"}");
        v.admin(200, "traders/" + second + "/role", "{\"role\":\"FIRM_ADMIN\"}");
        StageVenue.Client demoted = v.session("second@alpha.test");
        v.admin(200, "traders/" + second + "/role", "{\"role\":\"TRADER\"}");
        assertEquals(4401, demoted.awaitClosed());
        StageVenue.Client later = v.session("second@alpha.test");
        trader.rest(Side.BUY, PX, 1L, "");
        await("the copy", () -> fix(admin).size() == 3);
        assertEquals(0, fix(later).size());
        assertEquals(0, v.json(v.send(v.request("/health").GET()).body()).path("management").path("fixCopiesDropped").asInt());
        assertTrue(other > firm);
    }
}
