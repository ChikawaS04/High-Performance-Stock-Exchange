package http;

import com.fasterxml.jackson.databind.JsonNode;
import db.RequiresTestDatabase;
import db.TestDatabase;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static http.ManagementFixture.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * No secret, link, email, name or typed text in a log line, an audit row or {@code /health} (P24-7a, D17, amendment
 * e), over every action, refused ones and a database failure whose message quotes the row.
 */
@RequiresTestDatabase
class ManagementLogScanTest {

    @Test
    void nothingPrivateLeavesTheAnswer() throws Exception {
        PrintStream original = System.err;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setErr(new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
                captured.write(b);
                original.write(b);
            }
        }, true, StandardCharsets.UTF_8));
        List<String> secrets = new ArrayList<>(List.of("al.secret@a.test", "Al Secretname", "Quiet Holdings", "Requested Firm",
                "Requester Name", "req@secret.test", "typed rejection text", "typed ledger note", "typed key label", PASSWORD,
                ADMIN_PASSWORD, "Person of", "boss@quiet.test"));
        String audit;
        String health;
        try (ManagementFixture f = new ManagementFixture(false)) {
            secrets.add(f.adminCookie.substring(f.adminCookie.indexOf('=') + 1));
            JsonNode p = f.ok(201, f.admin("participants", "{\"name\":\"Quiet Holdings\",\"kind\":\"FIRM\",\"trader\":"
                    + "{\"displayName\":\"Al Secretname\",\"email\":\"al.secret@a.test\",\"role\":\"FIRM_ADMIN\"},\"limits\":" + LIMITS + "}"));
            long id = p.path("participantId").asLong();
            long al = p.path("trader").path("traderId").asLong();
            secrets.add(p.path("trader").path("setupLink").path("token").asText());
            for (int i = 0; i < 2; i++) {
                secrets.add(f.ok(200, f.admin("traders/" + al + "/setup-link", "{}")).path("setupLink").path("token").asText());
                f.use(secrets.get(secrets.size() - 1), PASSWORD);
            }
            String cookie = f.signIn("al.secret@a.test");
            secrets.add(cookie.substring(cookie.indexOf('=') + 1));
            long two = f.trader(id, "boss@quiet.test", "TRADER");
            for (long t : new long[]{two, two}) {
                f.admin("traders/" + t + "/role", "{\"role\":\"FIRM_ADMIN\"}");
                f.admin("traders/" + t + "/trading-right", "{\"allowed\":false}");
                f.admin("traders/" + t + "/disable", "{}");
                f.admin("traders/" + t + "/enable", "{}");
                f.admin("traders/" + t + "/sign-out", "{}");
            }
            JsonNode key = f.ok(201, f.admin("participants/" + id + "/keys",
                    "{\"traderId\":" + al + ",\"label\":\"typed key label\",\"trade\":true,\"read\":true}"));
            secrets.add(key.path("key").asText().substring(key.path("key").asText().indexOf('.') + 1));
            f.post("/api/firm/keys/" + key.path("keyId").asText() + "/revoke", "{}", cookie);
            f.post("/api/firm/traders", "{\"displayName\":\"Al Secretname\",\"email\":\"boss@quiet.test\",\"role\":\"TRADER\"}", cookie);
            f.ok(201, f.admin("participants/" + id + "/ledger", deposit(UUID.randomUUID(), 5L)
                    .replace("}", ",\"note\":\"typed ledger note\"}")));
            // The actions that go through the stage, done and refused (P24-7a-2). A reason is one of a list, never text.
            for (String body : List.of("{\"requestId\":\"" + UUID.randomUUID() + "\",\"kind\":\"CASH_WITHDRAWAL\",\"amount\":3,"
                    + "\"note\":\"typed ledger note\"}", "{\"requestId\":\"" + UUID.randomUUID() + "\",\"kind\":\"CASH_WITHDRAWAL\","
                    + "\"amount\":9,\"note\":\"typed ledger note\"}")) {
                int status = f.admin("participants/" + id + "/ledger", body).statusCode();
                assertTrue(status == 201 || status == 409, "a withdrawal answered " + status);
            }
            assertEquals(400, f.admin("participants/" + id + "/suspend", "{\"reason\":\"typed rejection text\"}").statusCode());
            f.ok(200, f.admin("participants/" + id + "/suspend", "{\"reason\":\"RISK\"}"));
            f.ok(200, f.admin("participants/" + id + "/reactivate", "{}"));
            f.ok(200, f.admin("participants/" + id + "/suspend", "{\"reason\":\"RISK\"}"));
            assertEquals(409, f.admin("participants/" + id + "/close", "{\"reason\":\"REQUESTED\"}").statusCode());   // 2 left
            f.admin("demo/reset", "{\"requestId\":\"" + UUID.randomUUID() + "\"}");
            f.ok(200, f.admin("participants/" + id + "/reactivate", "{}"));
            f.ok(200, f.admin("requests/" + f.request("FIRM", "req@secret.test", f.now + SECOND) + "/reject",
                    "{\"reason\":\"typed rejection text\"}"));
            f.ok(200, f.admin("requests/" + f.request("FIRM", "req@secret.test", f.now + SECOND) + "/approve", "{}"));
            f.admin("participants", "{\"name\":\"quiet holdings\",\"kind\":\"FIRM\",\"trader\":{\"displayName\":\"B\",\"role\":\"TRADER\"}}");
            // A failure the server describes with the whole row ("Failing row contains ..."): 500, and only its code is logged.
            TestDatabase.execute("ALTER TABLE trader ADD CONSTRAINT trader_test CHECK (display_name <> 'Al Secretname') NOT VALID");
            assertEquals(500, f.admin("participants/" + id + "/traders",
                    "{\"displayName\":\"Al Secretname\",\"email\":\"al.secret2@a.test\",\"role\":\"TRADER\"}").statusCode());
            for (String path : List.of("requests", "participants", "participants/" + id, "participants/" + id + "/keys", "audit")) {
                f.adminGet(path);
            }
            audit = TestDatabase.queryOne("SELECT string_agg(a::text, E'\\n') FROM admin_audit a");
            health = f.get("/health", null).body();
        } finally {
            System.setErr(original);
        }
        String log = captured.toString(StandardCharsets.UTF_8);
        assertTrue(log.contains("TRADER_DISABLED: trader ") && log.contains("trader_test"), log);
        assertTrue(secrets.size() >= 19, "gathered " + secrets.size());
        for (String s : secrets) {
            assertFalse(s.isEmpty());
            assertFalse(log.toLowerCase().contains(s.toLowerCase()), "in the log: " + s.substring(0, 4));
            assertFalse(audit.toLowerCase().contains(s.toLowerCase()), "in the audit: " + s.substring(0, 4));
            assertFalse(health.toLowerCase().contains(s.toLowerCase()), "in /health: " + s.substring(0, 4));
        }
    }
}
