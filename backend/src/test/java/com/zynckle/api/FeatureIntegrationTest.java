package com.zynckle.api;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.http.HttpResponse;

import static org.junit.jupiter.api.Assertions.*;

/** Previews (editing, private sharing, public links), weekly report email, error reports, LaTeX status. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FeatureIntegrationTest extends ApiTestSupport {
    private Session owner, member;

    @BeforeAll
    void people() throws Exception {
        owner = register("Lead");
        member = register("Mate");
        join(owner, member, "Mate", "MEMBER");
    }

    private String preview(String title) throws Exception {
        return ok(as(owner, "POST", "/api/previews", "{\"title\":\"" + title + "\",\"url\":\"https://example.com/\",\"kind\":\"url\"}")).get("id").asText();
    }

    @Test
    void previewsCanBeEdited() throws Exception {
        String id = preview("Marketing site");
        JsonNode edited = ok(as(owner, "PATCH", "/api/previews/" + id, "{\"title\":\"Marketing site v2\",\"description\":\"New hero\"}"));
        assertEquals("Marketing site v2", edited.get("title").asText());
        assertEquals("New hero", edited.get("description").asText());
        assertEquals(400, as(owner, "PATCH", "/api/previews/" + id, "{\"url\":\"javascript:alert(1)\"}").statusCode());
    }

    @Test
    void privatePreviewsAreHiddenFromOtherMembers() throws Exception {
        String id = preview("Unreleased redesign");
        ok(as(owner, "PATCH", "/api/previews/" + id, "{\"visibility\":\"private\",\"sharedWith\":[]}"));
        for (JsonNode p : ok(as(member, "GET", "/api/previews", null))) assertNotEquals(id, p.get("id").asText());
        assertEquals(404, as(member, "GET", "/api/previews/" + id, null).statusCode());
        assertEquals(404, as(member, "GET", "/api/previews/" + id + "/share-links", null).statusCode());
        // Neither global search nor the AI knowledge index may reveal it.
        assertFalse(ok(as(member, "GET", "/api/search?q=unreleased", null)).toString().contains(id));
        assertFalse(ok(as(member, "GET", "/api/ai/knowledge/search?q=unreleased", null)).toString().contains(id));
        assertTrue(ok(as(owner, "GET", "/api/search?q=unreleased", null)).toString().contains(id));
        // Only the owner (or an admin) decides who sees it.
        ok(as(owner, "PATCH", "/api/previews/" + id, "{\"visibility\":\"private\",\"sharedWith\":[\"" + member.userId() + "\"]}"));
        assertEquals(403, as(member, "PATCH", "/api/previews/" + id, "{\"visibility\":\"workspace\"}").statusCode());
        assertEquals("Unreleased redesign", ok(as(member, "GET", "/api/previews/" + id, null)).get("title").asText());
    }

    @Test
    void previewsCanBeSharedPubliclyUntilTheyBecomePrivate() throws Exception {
        String id = preview("Launch page");
        String url = ok(as(owner, "POST", "/api/previews/" + id + "/share-links", "{\"expiresInDays\":1}")).get("url").asText();
        JsonNode open = ok(send("GET", "/api/public" + url, null));
        assertEquals("preview", open.get("kind").asText());
        assertEquals("https://example.com/", open.get("url").asText());
        ok(as(owner, "PATCH", "/api/previews/" + id, "{\"visibility\":\"private\"}"));
        assertEquals(404, send("GET", "/api/public" + url, null).statusCode(), "making it private must close its public links");
        assertEquals(409, as(owner, "POST", "/api/previews/" + id + "/share-links", "{}").statusCode());
    }

    @Test
    void codeProjectPreviewsCanBeSharedPubliclyInASandbox() throws Exception {
        String code = ok(as(owner, "POST", "/api/code-projects", "{\"name\":\"Landing\"}")).get("id").asText();
        ok(send("POST", "/api/code-projects/" + code + "/files", "<h1>Hello site</h1>", "Cookie", owner.cookie(), "X-Zynckle-Request", "1", "x-file-path", "index.html"));
        String id = ok(as(owner, "POST", "/api/previews", "{\"title\":\"Landing\",\"kind\":\"code-site\",\"codeProjectId\":\"" + code + "\"}")).get("id").asText();
        JsonNode link = ok(as(owner, "POST", "/api/previews/" + id + "/share-links", "{}"));
        String site = ok(send("GET", "/api/public" + link.get("url").asText(), null)).get("url").asText();
        assertTrue(site.startsWith("/sites/"), site);
        HttpResponse<String> page = send("GET", site, null);
        assertEquals(200, page.statusCode());
        assertTrue(page.body().contains("Hello site"));
        String csp = page.headers().firstValue("Content-Security-Policy").orElse("");
        assertTrue(csp.startsWith("sandbox") && !csp.contains("allow-same-origin"), "a public site must stay in an opaque origin: " + csp);
        ok(as(owner, "DELETE", "/api/share-links/" + link.get("id").asText(), null));
        assertEquals(404, send("GET", "/api/public" + link.get("url").asText(), null).statusCode());
    }

    @Test
    void pushSubscriptionsAcceptOnlyRealPushServices() throws Exception {
        String key = ok(as(owner, "GET", "/api/push/key", null)).get("publicKey").asText();
        assertEquals(65, java.util.Base64.getUrlDecoder().decode(key).length);
        String keys = "\"p256dh\":\"" + key + "\",\"auth\":\"BTBZMqHH6r4Tts7J_aSIgg\"}";
        assertEquals(400, as(owner, "POST", "/api/push/subscriptions", "{\"endpoint\":\"http://169.254.169.254/latest\"," + keys).statusCode());
        assertEquals(400, as(owner, "POST", "/api/push/subscriptions", "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/test\",\"p256dh\":\"AAAA\",\"auth\":\"x\"}").statusCode());
        ok(as(owner, "POST", "/api/push/subscriptions", "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/test\"," + keys));
        ok(as(owner, "DELETE", "/api/push/subscriptions", "{\"endpoint\":\"https://fcm.googleapis.com/fcm/send/test\"}"));
        assertEquals(401, send("GET", "/api/push/key", null).statusCode());
    }

    @Test
    void deletingAPreviewRemovesItsLinks() throws Exception {
        String id = preview("Temporary");
        String url = ok(as(owner, "POST", "/api/previews/" + id + "/share-links", "{}")).get("url").asText();
        ok(as(owner, "DELETE", "/api/previews/" + id, null));
        assertEquals(404, send("GET", "/api/public" + url, null).statusCode());
    }

    @Test
    void previewCheckAcceptsThePostTheUiSends() throws Exception {
        HttpResponse<String> r = as(owner, "POST", "/api/previews/check", "{\"url\":\"http://127.0.0.1:1/\"}");
        assertEquals(200, r.statusCode(), r.body());
        assertTrue(json.readTree(r.body()).has("reachable"));
    }

    @Test
    void weeklyEmailExplainsWhenMailIsNotConfigured() throws Exception {
        HttpResponse<String> r = as(owner, "POST", "/api/insights/weekly/email", "{\"report\":\"## Shipped\\n- things\",\"to\":\"me\"}");
        assertEquals(503, r.statusCode(), r.body());
        assertTrue(r.body().contains("SMTP"), r.body());
    }

    @Test
    void onlyAdminsCanEmailTheWholeTeam() throws Exception {
        assertEquals(403, as(member, "POST", "/api/insights/weekly/email", "{\"report\":\"x\",\"to\":\"team\"}").statusCode());
        assertEquals(400, as(owner, "POST", "/api/insights/weekly/email", "{\"report\":\"\",\"to\":\"me\"}").statusCode());
    }

    @Test
    void browserErrorsAreAcceptedAndCounted() throws Exception {
        int before = ok(send("GET", "/api/health", null)).get("errorsLastHour").asInt();
        ok(send("POST", "/api/client-errors", "{\"message\":\"TypeError: x is undefined\",\"source\":\"app.js:1:2\",\"page\":\"/projects\"}"));
        assertEquals(before + 1, ok(send("GET", "/api/health", null)).get("errorsLastHour").asInt());
        assertEquals(400, send("POST", "/api/client-errors", "{\"message\":\"\"}").statusCode());
    }

    @Test
    void latexStatusSaysWhichEngineCompiles() throws Exception {
        JsonNode status = ok(send("GET", "/api/latex/status", null));
        String engine = status.get("engine").asText();
        assertTrue(engine.equals("tex") || engine.equals("preview"), engine);
        if (engine.equals("preview")) assertTrue(status.get("message").asText().contains("simplified"));
        HttpResponse<String> pdf = as(owner, "POST", "/api/latex/compile", "{\"source\":\"\\\\documentclass{article}\\\\begin{document}Hello\\\\end{document}\"}");
        assertEquals(200, pdf.statusCode(), pdf.body());
        assertTrue(pdf.body().startsWith("%PDF"), "not a PDF");
    }

    @Test
    void savedViewsAreStoredAndValidated() throws Exception {
        StringBuilder many = new StringBuilder("[");
        for (int i = 0; i < 15; i++) many.append(i == 0 ? "" : ",").append("{\"id\":\"v").append(i).append("\",\"name\":\"View number ").append(i)
            .append("\",\"projectId\":\"p-1\",\"layout\":\"calendar\",\"filter\":\"").append("x".repeat(80)).append("\",\"priority\":\"High\",\"assignee\":\"Me\"}");
        many.append("]");
        JsonNode prefs = ok(as(owner, "PATCH", "/api/auth/preferences", "{\"savedViews\":" + many + "}"));
        assertEquals(15, prefs.get("savedViews").size(), "more than 2,000 characters of views must fit");
        assertEquals("calendar", prefs.at("/savedViews/0/layout").asText());
        assertEquals(15, ok(as(owner, "GET", "/api/auth/me", null)).at("/preferences/savedViews").size());
        // Bad values are cleaned up or rejected.
        JsonNode cleaned = ok(as(owner, "PATCH", "/api/auth/preferences", "{\"savedViews\":[{\"name\":\"Odd\",\"layout\":\"<script>\",\"priority\":\"Mega\",\"assignee\":\"a b\"}]}"));
        assertEquals("board", cleaned.at("/savedViews/0/layout").asText());
        assertEquals("Any", cleaned.at("/savedViews/0/priority").asText());
        assertEquals("Anyone", cleaned.at("/savedViews/0/assignee").asText());
        assertEquals(400, as(owner, "PATCH", "/api/auth/preferences", "{\"savedViews\":[{\"name\":\"\"}]}").statusCode());
    }

    @Test
    void reviewedPlansBecomeSubtasksWithEstimates() throws Exception {
        String project = ok(as(owner, "POST", "/api/projects", "{\"name\":\"Launch\"}")).get("id").asText();
        String other = ok(as(owner, "POST", "/api/projects", "{\"name\":\"Other\"}")).get("id").asText();
        String parent = ok(as(owner, "POST", "/api/projects/" + project + "/tasks", "{\"title\":\"Ship it\"}")).get("id").asText();
        String plan = "{\"parentId\":\"" + parent + "\",\"tasks\":[{\"title\":\"Draft\",\"estimateHours\":2.5,\"assigneeId\":\"" + member.userId() + "\"},{\"title\":\"Check\",\"assigneeId\":\"" + member.userId() + "\"}]}";
        JsonNode made = ok(as(owner, "POST", "/api/projects/" + project + "/tasks/bulk", plan));
        String sub = made.at("/0/id").asText();
        assertEquals(parent, made.at("/0/parentId").asText());
        assertEquals(2.5, made.at("/0/estimateHours").asDouble());
        assertEquals(1, made.at("/1/position").asInt(), "the plan's order is kept");
        assertTrue(as(member, "GET", "/api/notifications", null).body().contains("2 tasks assigned to you"), "one notification for the whole plan");

        assertEquals(400, as(owner, "POST", "/api/projects/" + other + "/tasks/bulk", plan).statusCode(), "a parent in another project");
        assertEquals(400, as(owner, "POST", "/api/projects/" + project + "/tasks/bulk", plan.replace(parent, sub)).statusCode(), "one level only");
        assertEquals(400, as(owner, "PATCH", "/api/tasks/" + sub, "{\"estimateHours\":-1}").statusCode());
        assertTrue(ok(as(owner, "PATCH", "/api/tasks/" + sub, "{\"estimateHours\":null}")).get("estimateHours").isNull());

        ok(as(owner, "DELETE", "/api/tasks/" + parent, null));
        assertTrue(ok(as(owner, "GET", "/api/tasks/" + sub, null)).get("parentId").isNull(), "deleting a task keeps its subtasks");
    }

    @Test
    void sandboxedTexCannotReadFilesOutsideItsFolder() throws Exception {
        JsonNode status = ok(send("GET", "/api/latex/status", null));
        Assumptions.assumeTrue("tex".equals(status.get("engine").asText()), "needs TeX Live or Tectonic on this machine");
        java.nio.file.Path secret = java.nio.file.Files.createTempFile("zynckle-secret", ".tex");
        java.nio.file.Files.writeString(secret, "TOPSECRET");
        try {
            String path = secret.toAbsolutePath().toString().replace("\\", "/");
            HttpResponse<String> r = as(owner, "POST", "/api/latex/compile",
                "{\"source\":\"\\\\documentclass{article}\\\\begin{document}\\\\input{" + path + "}\\\\end{document}\"}");
            assertNotEquals(200, r.statusCode(), "TeX read a file outside its folder");
        } finally { java.nio.file.Files.deleteIfExists(secret); }
    }
}
