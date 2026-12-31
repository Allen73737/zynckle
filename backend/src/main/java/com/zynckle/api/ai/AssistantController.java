package com.zynckle.api.ai;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zynckle.api.ai.rag.RagService;
import com.zynckle.api.ai.rag.TextTools;
import com.zynckle.api.common.RateLimiter;
import com.zynckle.api.insight.InsightsController;
import com.zynckle.api.security.CurrentUser;
import com.zynckle.api.task.TaskFeatures;
import com.zynckle.api.task.TaskViews;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Zynckle AI: streaming chat grounded in workspace knowledge, private conversations, and the
 * knowledge index endpoints. The wire format matches the Node API so the frontend is shared.
 */
@RestController
@RequestMapping("/api/ai")
public class AssistantController {
    private static final Set<String> CITE_MODES = Set.of("general", "explain", "review", "bug", "database", "docs");

    private final AiClient ai;
    private final RagService rag;
    private final ConversationRepository conversations;
    private final JdbcTemplate jdbc;
    private final AiSettings settings;
    private final ObjectMapper json;
    private final RateLimiter limiter;
    private final InsightsController.Insights insights;
    private final ArchitectureController architectures;
    private final Map<String, Integer> dailyCounts = new ConcurrentHashMap<>();

    public AssistantController(AiClient ai, RagService rag, ConversationRepository conversations, JdbcTemplate jdbc, AiSettings settings, ObjectMapper json, RateLimiter limiter, InsightsController.Insights insights, ArchitectureController architectures) {
        this.ai = ai;
        this.rag = rag;
        this.conversations = conversations;
        this.jdbc = jdbc;
        this.settings = settings;
        this.json = json;
        this.limiter = limiter;
        this.insights = insights;
        this.architectures = architectures;
    }

    // ---- Limits ------------------------------------------------------------------

    private void checkLimits(CurrentUser me) {
        limiter.check("ai:" + me.userId(), settings.getInt("AI_REQUESTS_PER_MINUTE", 20), 60_000);
        String day = LocalDate.now(ZoneOffset.UTC).toString();
        dailyCounts.keySet().removeIf(k -> !k.endsWith(day));
        int perDay = settings.getInt("AI_REQUESTS_PER_DAY", 400);
        if (dailyCounts.merge(me.userId() + ":" + day, 1, Integer::sum) > perDay) throw new AiException(429, "Daily AI limit of " + perDay + " requests reached. It resets at midnight UTC.");
    }

    /** The user's saved provider and model, used when a request does not name one. */
    private String[] preferredModel(CurrentUser me) {
        String prefs = jdbc.queryForList("SELECT preferences FROM app_user WHERE id = ?", String.class, me.userId()).stream().findFirst().orElse(null);
        try {
            JsonNode node = prefs == null ? null : json.readTree(prefs);
            if (node == null) return new String[] {null, null};
            String provider = node.path("aiProvider").asText("");
            String model = node.path("aiModel").asText("");
            return new String[] {provider.isBlank() ? null : provider, model.isBlank() ? null : model};
        } catch (IOException e) {
            return new String[] {null, null};
        }
    }

    // ---- Context -----------------------------------------------------------------

    /** Numbered context blocks shared by explicit selection and retrieval, with one character budget. */
    private static final class Context {
        final List<String> blocks = new ArrayList<>();
        final List<Map<String, Object>> sources = new ArrayList<>();
        int budget;

        Context(int budget) { this.budget = budget; }

        int add(String label, String text, Map<String, Object> source, int cap) {
            int room = Math.min(budget, cap);
            if (room <= 200 || text == null || text.isBlank()) return 0;
            String slice = text.length() > room ? text.substring(0, room) + "\n…[truncated]" : text;
            budget -= slice.length();
            int n = sources.size() + 1;
            blocks.add("<context source=\"[" + n + "] " + label.replace('"', '\'') + "\">\n" + slice + "\n</context>");
            Map<String, Object> numbered = new LinkedHashMap<>();
            numbered.put("n", n);
            numbered.putAll(source);
            sources.add(numbered);
            return slice.length();
        }
    }

    private static Map<String, Object> source(String type, String id, String label, String link) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("type", type); s.put("id", id); s.put("label", label); s.put("link", link);
        return s;
    }

    private static String text(Object value) {
        if (value instanceof java.sql.Clob clob) {
            try { return clob.getSubString(1, (int) clob.length()); } catch (Exception e) { return ""; }
        }
        return value == null ? "" : String.valueOf(value);
    }

    private Context buildContext(CurrentUser me, Map<String, Object> spec) {
        Context context = new Context(settings.getInt("AI_CONTEXT_CHARS", 28_000));
        if (spec == null) return context;
        Object projectId = spec.get("projectId");
        if (projectId instanceof String pid && !pid.isBlank()) {
            List<Map<String, Object>> found = jdbc.queryForList("SELECT * FROM project WHERE id = ? AND workspace_id = ?", pid, me.workspaceId());
            if (!found.isEmpty()) {
                Map<String, Object> p = found.get(0);
                StringBuilder sb = new StringBuilder("Project: " + p.get("name") + "\nStatus: " + p.get("status") + "\nDeadline: " + p.get("due_date") + "\nDescription: " + text(p.get("description")) + "\nTasks:\n");
                for (Map<String, Object> t : jdbc.queryForList("SELECT title, status, priority, due_date, description FROM task WHERE project_id = ? LIMIT 80", pid)) {
                    String description = text(t.get("description"));
                    sb.append("- [").append(t.get("status")).append("] ").append(t.get("title")).append(" (priority ").append(t.get("priority")).append(", due ").append(t.get("due_date")).append(")")
                      .append(description.isBlank() ? "" : " — " + description.substring(0, Math.min(160, description.length()))).append('\n');
                }
                context.add("project: " + p.get("name"), sb.toString(), source("project", pid, String.valueOf(p.get("name")), "/projects/" + pid), Integer.MAX_VALUE);
            }
        }
        if (spec.get("documentIds") instanceof List<?> ids) {
            for (Object id : ids.stream().limit(6).toList()) {
                List<Map<String, Object>> found = jdbc.queryForList("SELECT * FROM document WHERE id = ? AND workspace_id = ?", String.valueOf(id), me.workspaceId());
                if (found.isEmpty() || !com.zynckle.api.document.DocumentsController.canSee(found.get(0), me)) continue;
                Map<String, Object> d = found.get(0);
                boolean latex = "latex".equals(d.get("type"));
                String content = text(d.get("content"));
                context.add("document: " + d.get("title"), latex ? content : TextTools.htmlToText(content),
                    source(latex ? "latex" : "document", String.valueOf(id), String.valueOf(d.get("title")), latex ? "/latex?doc=" + id : "/documents?doc=" + id), Integer.MAX_VALUE);
            }
        }
        if (Boolean.TRUE.equals(spec.get("workspace"))) {
            StringBuilder sb = new StringBuilder("Workspace: " + me.workspaceName() + "\nProjects:\n");
            for (Map<String, Object> p : jdbc.queryForList("""
                    SELECT p.name, p.status, (SELECT COUNT(*) FROM task t WHERE t.project_id = p.id AND t.status <> 'Done') AS open_tasks
                    FROM project p WHERE p.workspace_id = ?""", me.workspaceId())) {
                sb.append("- ").append(p.get("name")).append(" (").append(p.get("status")).append("; ").append(p.get("open_tasks")).append(" open tasks)\n");
            }
            context.add("workspace overview", sb.toString(), source("workspace", me.workspaceId(), "Workspace overview", "/"), Integer.MAX_VALUE);
        }
        return context;
    }

    /** Compact id index so proposed actions can reference real projects, tasks and people. */
    private String workspaceIndex(CurrentUser me) {
        StringBuilder sb = new StringBuilder("Workspace index (ids for actions):\nProjects:\n");
        for (Map<String, Object> p : jdbc.queryForList("SELECT id, name, status FROM project WHERE workspace_id = ? ORDER BY updated_at DESC LIMIT 40", me.workspaceId())) {
            sb.append("- ").append(p.get("id")).append(" · ").append(p.get("name")).append(" (").append(p.get("status")).append(")\n");
        }
        sb.append("Open tasks (most recent first):\n");
        for (Map<String, Object> t : jdbc.queryForList("""
                SELECT t.id, t.title, t.status, t.due_date, p.name AS project FROM task t JOIN project p ON p.id = t.project_id
                WHERE p.workspace_id = ? AND COALESCE(t.done, FALSE) = FALSE AND t.status <> 'Done' ORDER BY t.updated_at DESC LIMIT 80""", me.workspaceId())) {
            sb.append("- ").append(t.get("id")).append(" · ").append(t.get("title")).append(" [").append(t.get("status")).append("] in ").append(t.get("project"))
              .append(t.get("due_date") != null && !"No date".equals(t.get("due_date")) ? ", due " + t.get("due_date") : "").append('\n');
        }
        sb.append("Members:\n");
        for (Map<String, Object> m : jdbc.queryForList("SELECT u.id, u.display_name, w.role FROM workspace_member w JOIN app_user u ON u.id = w.user_id WHERE w.workspace_id = ?", me.workspaceId())) {
            sb.append("- ").append(m.get("id")).append(" · ").append(m.get("display_name")).append(" (").append(m.get("role")).append(")\n");
        }
        return sb.toString();
    }

    // ---- Retrieval -----------------------------------------------------------------

    /** The last few turns, shortened, for the planning calls. */
    private static String transcript(List<Map<String, String>> history) {
        StringBuilder transcript = new StringBuilder();
        for (Map<String, String> m : history.subList(Math.max(0, history.size() - 6), history.size())) {
            String content = m.get("content");
            transcript.append(m.get("role").toUpperCase(Locale.ROOT)).append(": ").append(content, 0, Math.min(1500, content.length())).append("\n\n");
        }
        return transcript.toString();
    }

    private List<String> planQueries(AiClient.Resolved provider, List<Map<String, String>> history) {
        try {
            String raw = ai.complete(provider, List.of(Map.of("role", "system", "content", Prompts.QUERY_PLANNER), Map.of("role", "user", "content", transcript(history))), 0, 300, Duration.ofSeconds(12));
            JsonNode plan = json.readTree(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1));
            List<String> queries = new ArrayList<>();
            if (plan.path("standalone").isTextual()) queries.add(plan.path("standalone").asText());
            plan.path("queries").forEach(q -> { if (q.isTextual()) queries.add(q.asText()); });
            return queries.stream().filter(q -> !q.isBlank()).map(q -> q.length() > 300 ? q.substring(0, 300) : q).limit(6).toList();
        } catch (RuntimeException | IOException e) {
            return List.of();
        }
    }

    /** The latest message, plus the previous one when it reads like a follow-up. */
    private static List<String> autoQueries(List<Map<String, String>> history) {
        List<String> users = history.stream().filter(m -> "user".equals(m.get("role"))).map(m -> m.get("content")).toList();
        if (users.isEmpty()) return List.of();
        String last = users.get(users.size() - 1);
        List<String> queries = new ArrayList<>(List.of(last.length() > 2000 ? last.substring(0, 2000) : last));
        if (users.size() > 1 && last.trim().split("\\s+").length < 14) {
            String previous = users.get(users.size() - 2);
            queries.add(previous.substring(0, Math.min(600, previous.length())) + " " + last);
        }
        return queries;
    }

    private Map<String, Object> retrieve(CurrentUser me, AiClient.Resolved provider, Context context, List<String> queries, String ragMode) {
        List<String> exclude = context.sources.stream()
            .filter(s -> List.of("document", "latex", "project").contains(s.get("type")))
            .map(s -> ("latex".equals(s.get("type")) ? "document" : s.get("type")) + ":" + s.get("id")).toList();
        boolean deep = "deep".equals(ragMode);
        RagService.Result result = rag.search(me.workspaceId(), queries, deep ? 20 : 8, null, exclude);
        List<RagService.Hit> hits = result.hits();
        boolean reranked = false;
        if (deep && hits.size() > 3) {
            List<RagService.Hit> ordered = rerank(provider, queries.get(0), hits);
            reranked = ordered != hits;
            hits = ordered.subList(0, Math.min(12, ordered.size()));
        }
        int used = addPassages(context, hits, String.join(" ", queries), Math.min(settings.getInt("RAG_CONTEXT_CHARS", 14_000), context.budget), 3200);
        Map<String, Object> retrieval = new LinkedHashMap<>();
        retrieval.put("rag", ragMode);
        retrieval.put("mode", result.mode());
        retrieval.put("queries", result.queries());
        retrieval.put("tookMs", result.tookMs());
        retrieval.put("passages", used);
        retrieval.put("indexed", Map.of("chunks", result.chunks(), "sources", result.sources()));
        retrieval.put("reranked", reranked);
        return retrieval;
    }

    /** Add search hits as numbered, citable context, skipping passages already there. Returns how many were added. */
    private static int addPassages(Context context, List<RagService.Hit> hits, String query, int room, int cap) {
        int used = 0;
        for (RagService.Passage passage : RagService.toPassages(hits)) {
            if (room < 300) break;
            RagService.Chunk first = passage.first();
            String where = passage.location() == null || passage.location().isBlank() ? "" : " (" + passage.location() + ")";
            Map<String, Object> s = source(first.type, first.sourceId, first.title, first.link);
            s.put("location", passage.location() == null || passage.location().isBlank() ? null : passage.location());
            if (context.sources.stream().anyMatch(o -> Objects.equals(o.get("id"), s.get("id")) && Objects.equals(o.get("location"), s.get("location")) && o.containsKey("retrieved"))) continue;
            s.put("snippet", TextTools.snippet(passage.text(), query, 260));
            s.put("score", Math.round(passage.score() * 1000) / 1000.0);
            s.put("retrieved", true);
            int size = context.add(first.type + ": " + first.title + where, passage.text(), s, Math.min(room, cap));
            if (size == 0) break;
            room -= size;
            used++;
        }
        return used;
    }

    // ---- Research: the model chooses its own lookups ------------------------------------

    private static final int RESEARCH_ROUNDS = 4, RESEARCH_STEPS = 8;

    /**
     * Let the model look things up over several rounds before answering: search, open items in full,
     * list tasks, check project health. Every tool is read-only and limited to what this user can see,
     * so text found along the way cannot make it change or reveal anything.
     */
    private void research(CurrentUser me, Prepared p, Consumer<String> onStep, BooleanSupplier cancelled) {
        long started = System.nanoTime();
        Context context = p.research();
        int selected = context.sources.size(); // what the user picked; everything after this was found
        List<Map<String, String>> history = p.messages().stream().filter(m -> !"system".equals(m.get("role"))).toList();
        String question = transcript(history), system = Prompts.RESEARCHER + "\n\nToday is " + LocalDate.now(ZoneOffset.UTC) + ".\n\n" + workspaceIndex(me);
        List<String> steps = new ArrayList<>(), searches = new ArrayList<>();
        Set<String> tried = new HashSet<>();
        for (int round = 0; round < RESEARCH_ROUNDS && context.budget > 1000 && !cancelled.getAsBoolean(); round++) {
            StringBuilder found = new StringBuilder();
            for (int i = 0; i < context.blocks.size(); i++) found.append(context.sources.get(i).get("type")).append(':').append(context.sources.get(i).get("id")).append('\n').append(context.blocks.get(i)).append("\n\n");
            JsonNode plan;
            try {
                String raw = ai.complete(p.provider(), List.of(Map.of("role", "system", "content", system),
                    Map.of("role", "user", "content", "Conversation:\n" + question + "\nFound so far:\n" + (found.isEmpty() ? "nothing yet" : found))), 0, 400, Duration.ofSeconds(25));
                plan = json.readTree(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1));
            } catch (RuntimeException | IOException e) { break; } // answer from what was found
            boolean progressed = false;
            for (JsonNode step : plan.path("steps")) {
                if (steps.size() >= RESEARCH_STEPS || !tried.add(step.toString())) continue;
                String done;
                try { done = lookUp(me, context, step, searches); } catch (RuntimeException e) { continue; } // one bad lookup must not lose the answer
                if (done == null) continue;
                progressed = true;
                steps.add(done);
                onStep.accept(done);
            }
            if (!progressed) break;
        }
        if (steps.isEmpty()) { // the model would not plan: fall back to one normal search
            List<String> queries = autoQueries(history);
            addPassages(context, rag.search(me.workspaceId(), queries, 8, null, List.of()).hits(), String.join(" ", queries), context.budget, 3200);
        }
        context.sources.subList(selected, context.sources.size()).forEach(s -> s.put("retrieved", true));
        p.retrieval().putAll(Map.of("queries", searches, "steps", steps, "passages", context.blocks.size(), "tookMs", (System.nanoTime() - started) / 1_000_000));
        if (!context.blocks.isEmpty()) p.messages().add(1, reference(context, p.mode()));
    }

    /** Run one lookup. Returns what was done, for the progress list, or null when it was not possible. */
    private String lookUp(CurrentUser me, Context context, JsonNode step, List<String> searches) {
        switch (step.path("tool").asText()) {
            case "search" -> {
                String query = step.path("query").asText("").trim();
                if (query.isEmpty()) return null;
                if (query.length() > 300) query = query.substring(0, 300);
                searches.add(query);
                int n = addPassages(context, rag.search(me.workspaceId(), List.of(query), 6, null, List.of()).hits(), query, Math.min(6000, context.budget), 1600);
                return "Searched “" + query + "” · " + (n == 0 ? "nothing new" : n + " found");
            }
            case "read" -> {
                String[] ref = step.path("id").asText("").split(":", 2);
                String title = ref.length == 2 ? open(me, context, ref[0], ref[1]) : null;
                return title == null ? null : "Read " + title;
            }
            case "tasks" -> {
                StringBuilder sql = new StringBuilder("SELECT t.id, t.title, t.status, t.priority, t.due_date, p.name AS project, u.display_name AS assignee FROM task t JOIN project p ON p.id = t.project_id LEFT JOIN app_user u ON u.id = t.assignee_id WHERE p.workspace_id = ?");
                List<Object> args = new ArrayList<>(List.of(me.workspaceId()));
                for (String[] f : new String[][]{ { "projectId", "t.project_id" }, { "assigneeId", "t.assignee_id" }, { "status", "t.status" } }) {
                    if (step.path(f[0]).asText("").isBlank()) continue;
                    sql.append(" AND ").append(f[1]).append(" = ?");
                    args.add(step.path(f[0]).asText());
                }
                boolean overdue = step.path("overdue").asBoolean();
                if (overdue) { sql.append(" AND t.status <> 'Done' AND t.due_date LIKE '____-__-__' AND t.due_date < ?"); args.add(LocalDate.now(ZoneOffset.UTC).toString()); }
                List<Map<String, Object>> rows = jdbc.queryForList(sql + " ORDER BY t.due_date LIMIT 60", args.toArray());
                StringBuilder text = new StringBuilder(rows.size() + " matching tasks" + (rows.size() == 60 ? " (first 60)" : "") + "\n");
                for (Map<String, Object> t : rows) text.append("- task:").append(t.get("id")).append(" · ").append(t.get("title")).append(" [").append(t.get("status")).append(", ").append(t.get("priority")).append("] in ").append(t.get("project"))
                    .append(", due ").append(t.get("due_date")).append(", ").append(Objects.toString(t.get("assignee"), "unassigned")).append('\n');
                // Padded so that even "0 matching tasks" is kept as evidence.
                context.add("task list", "Tasks in this workspace, filtered by " + step + ". " + "Dates are due dates; compare them with today's date before calling anything late. An empty list means there are no such tasks. This list is complete unless it says otherwise.\n" + text, source("workspace", me.workspaceId(), overdue ? "Overdue tasks" : "Task list", "/tasks"), 6000);
                return "Checked " + (overdue ? "overdue tasks" : "tasks") + " · " + rows.size() + " found";
            }
            case "health" -> {
                context.add("workspace health", insights.asContext(me), source("workspace", me.workspaceId(), "Workspace health", "/"), 6000);
                return "Checked project health and deadlines";
            }
            default -> { return null; }
        }
    }

    /** Add one whole item the user is allowed to see. Returns its title, or null when there is no such item for them. */
    private String open(CurrentUser me, Context context, String type, String id) {
        String title, body, link;
        switch (type) {
            case "document", "latex" -> {
                Map<String, Object> d = jdbc.queryForList("SELECT * FROM document WHERE id = ? AND workspace_id = ?", id, me.workspaceId()).stream().findFirst().orElse(null);
                if (d == null || !com.zynckle.api.document.DocumentsController.canSee(d, me)) return null;
                boolean latex = "latex".equals(d.get("type"));
                type = latex ? "latex" : "document";
                title = String.valueOf(d.get("title"));
                body = latex ? text(d.get("content")) : TextTools.htmlToText(text(d.get("content")));
                link = (latex ? "/latex?doc=" : "/documents?doc=") + id;
            }
            case "task" -> {
                Map<String, Object> t = jdbc.queryForList("SELECT t.*, p.name AS project FROM task t JOIN project p ON p.id = t.project_id WHERE t.id = ? AND p.workspace_id = ?", id, me.workspaceId()).stream().findFirst().orElse(null);
                if (t == null) return null;
                title = String.valueOf(t.get("title"));
                StringBuilder sb = new StringBuilder("Task: " + title + "\nProject: " + t.get("project") + "\nStatus: " + t.get("status") + "\nPriority: " + t.get("priority") + "\nDue: " + t.get("due_date") + "\n\n" + text(t.get("description")) + "\n\nComments:\n");
                for (Map<String, Object> c : jdbc.queryForList("SELECT author_name, body FROM task_comment WHERE task_id = ? ORDER BY created_at DESC LIMIT 50", id)) sb.append("- ").append(c.get("author_name")).append(": ").append(text(c.get("body"))).append('\n');
                body = sb.toString();
                link = "/projects/" + t.get("project_id") + "?task=" + id;
            }
            case "code-file" -> {
                Map<String, Object> f = jdbc.queryForList("SELECT path, storage_key, code_project_id FROM code_file WHERE id = ? AND workspace_id = ? AND is_binary = FALSE", id, me.workspaceId()).stream().findFirst().orElse(null);
                if (f == null) return null;
                title = String.valueOf(f.get("path"));
                body = rag.readBlob(String.valueOf(f.get("storage_key")));
                link = "/code/" + f.get("code_project_id") + "?file=" + id;
            }
            default -> { return null; }
        }
        return context.add(type + ": " + title, body, source(type, id, title, link), 9000) == 0 ? null : "“" + title + "”";
    }

    private static Map<String, String> reference(Context context, String mode) {
        return Map.of("role", "system", "content", "Reference material for this request:\n" + String.join("\n\n", context.blocks) + (CITE_MODES.contains(mode) ? "\n\n" + Prompts.CITATION_RULES : ""));
    }

    /**
     * Deep mode: one short model call orders the fused candidates by how directly they answer
     * the question. Falls back to the fused order on any failure. Returned hits carry a
     * descending score so later merging keeps the model's order.
     */
    private List<RagService.Hit> rerank(AiClient.Resolved provider, String question, List<RagService.Hit> hits) {
        StringBuilder list = new StringBuilder();
        for (int i = 0; i < hits.size(); i++) {
            RagService.Chunk c = hits.get(i).chunk();
            String text = c.text.replaceAll("\\s+", " ");
            list.append('[').append(i + 1).append("] ").append(c.type).append(": ").append(c.title).append(" — ").append(text, 0, Math.min(320, text.length())).append('\n');
        }
        try {
            String raw = ai.complete(provider, List.of(
                Map.of("role", "system", "content", Prompts.RERANK),
                Map.of("role", "user", "content", "Question: " + question + "\n\nCandidates:\n" + list)), 0, 200, Duration.ofSeconds(12));
            JsonNode order = json.readTree(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)).path("ranking");
            List<RagService.Hit> out = new ArrayList<>();
            Set<Integer> used = new HashSet<>();
            for (JsonNode n : order) {
                int i = n.asInt() - 1;
                if (i >= 0 && i < hits.size() && used.add(i)) out.add(hits.get(i));
            }
            if (out.isEmpty()) return hits;
            // Unranked candidates are the ones the model judged irrelevant: drop them.
            List<RagService.Hit> scored = new ArrayList<>();
            for (int i = 0; i < out.size(); i++) {
                RagService.Hit h = out.get(i);
                scored.add(new RagService.Hit(h.chunk(), 1.0 - (double) i / out.size(), h.lexical(), h.semantic()));
            }
            return scored;
        } catch (RuntimeException | IOException e) {
            return hits;
        }
    }

    // ---- Request preparation ------------------------------------------------------------

    private record Prepared(String mode, AiClient.Resolved provider, List<Map<String, String>> messages, double temperature,
                            String conversationId, List<Map<String, Object>> sources, String section, Map<String, Object> retrieval, boolean firstTurn, Context research) {}

    private static String message(Map<String, Object> body) {
        Object value = body.get("message");
        if (!(value instanceof String s) || s.isBlank()) throw new AiException(400, "Message is required");
        if (s.length() > 16_000) throw new AiException(400, "Message must be 16000 characters or fewer");
        return s;
    }

    @SuppressWarnings("unchecked")
    private Prepared prepare(CurrentUser me, Map<String, Object> body) {
        String mode = Prompts.MODES.containsKey(String.valueOf(body.get("mode"))) ? String.valueOf(body.get("mode")) : "general";
        String[] preferred = preferredModel(me);
        String requestedProvider = body.get("provider") instanceof String rp && !rp.isBlank() ? rp : preferred[0];
        String requestedModel = body.get("model") instanceof String rm && !rm.isBlank() ? rm : requestedProvider != null && requestedProvider.equals(preferred[0]) ? preferred[1] : null;
        AiClient.Resolved provider = ai.resolve(requestedProvider, requestedModel);
        Map<String, Object> spec = body.get("context") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        Context context = buildContext(me, spec);
        if ("brief".equals(mode)) context.add("workspace health", insights.asContext(me), source("workspace", me.workspaceId(), "Workspace health", "/"), Integer.MAX_VALUE);
        if ("weekly".equals(mode)) context.add("the last seven days", insights.weeklyContext(me), source("workspace", me.workspaceId(), "Last 7 days", "/"), Integer.MAX_VALUE);
        List<Map<String, String>> history = new ArrayList<>();
        String conversationId = null;
        String section = null;
        boolean firstTurn = false;

        if ("architecture".equals(mode)) {
            section = String.valueOf(body.get("section"));
            if (!Prompts.ARCHITECTURE_SECTIONS.containsKey(section)) throw new AiException(400, "Unknown architecture section");
            String description = String.valueOf(body.getOrDefault("description", ""));
            if (description.length() < 20) throw new AiException(400, "Project description must be at least 20 characters");
            String overview = body.get("overview") instanceof String o && !"overview".equals(section) ? o.substring(0, Math.min(6000, o.length())) : "";
            String guidance = body.get("guidance") instanceof String g ? g.substring(0, Math.min(1000, g.length())) : "";
            history.add(Map.of("role", "user", "content", "Project description from the user:\n\"\"\"\n" + description.substring(0, Math.min(8000, description.length())) + "\n\"\"\"\n"
                + (overview.isEmpty() ? "" : "\nAgreed system overview (keep consistent with it):\n\"\"\"\n" + overview + "\n\"\"\"\n")
                + (guidance.isEmpty() ? "" : "\nExtra guidance for this section: " + guidance + "\n")
                + "\nWrite this section now: " + Prompts.ARCHITECTURE_SECTIONS.get(section)));
        } else if (body.get("conversationId") instanceof String cid && !cid.isBlank()) {
            if (conversations.summary(me.workspaceId(), me.userId(), cid).isEmpty()) throw new AiException(404, "Conversation not found");
            conversationId = cid;
            if (Boolean.TRUE.equals(body.get("regenerate"))) conversations.dropTrailingAssistant(cid);
            else conversations.addMessage(cid, "user", message(body), null, null, null, null);
            if (!spec.isEmpty()) conversations.updateContext(cid, spec);
            List<Map<String, Object>> stored = conversations.messages(cid);
            for (Map<String, Object> m : stored.subList(Math.max(0, stored.size() - 30), stored.size())) history.add(Map.of("role", String.valueOf(m.get("role")), "content", String.valueOf(m.get("content"))));
        } else if (Boolean.TRUE.equals(body.get("persist"))) {
            String text = message(body);
            String title = text.replaceAll("\\s+", " ").trim();
            conversationId = conversations.create(me.workspaceId(), me.userId(), title.substring(0, Math.min(70, title.length())), mode, spec);
            conversations.addMessage(conversationId, "user", text, null, null, null, null);
            history.add(Map.of("role", "user", "content", text));
            firstTurn = true;
        } else {
            if (!(body.get("messages") instanceof List<?> list) || list.isEmpty() || list.size() > 60) throw new AiException(400, "Provide between 1 and 60 messages");
            for (Object item : list) {
                if (item instanceof Map<?, ?> m && ("user".equals(m.get("role")) || "assistant".equals(m.get("role"))) && m.get("content") instanceof String c && !c.isBlank()) {
                    history.add(Map.of("role", String.valueOf(m.get("role")), "content", c.substring(0, Math.min(16_000, c.length()))));
                }
            }
            if (history.size() > 30) history = new ArrayList<>(history.subList(history.size() - 30, history.size()));
            if (history.isEmpty()) throw new AiException(400, "Provide between 1 and 60 messages");
        }

        String ragMode = List.of("off", "auto", "deep", "agent").contains(String.valueOf(body.get("rag"))) ? String.valueOf(body.get("rag")) : "auto";
        Map<String, Object> retrieval = null;
        // Research runs later, inside the response, so its steps can be shown as they happen.
        boolean research = "agent".equals(ragMode) && CITE_MODES.contains(mode);
        if (research) retrieval = new LinkedHashMap<>(Map.of("rag", ragMode, "mode", "research"));
        else if (!"off".equals(ragMode) && (CITE_MODES.contains(mode) || "write".equals(mode))) {
            List<String> queries = new ArrayList<>();
            if ("deep".equals(ragMode)) queries.addAll(planQueries(provider, history));
            queries.addAll(autoQueries(history));
            retrieval = retrieve(me, provider, context, queries, ragMode);
        }

        List<Map<String, String>> messages = new ArrayList<>();
        messages.add(Map.of("role", "system", "content", Prompts.MODES.get(mode) + "\n\nToday is " + LocalDate.now(ZoneOffset.UTC) + ". The user is " + me.name() + " in workspace \"" + me.workspaceName() + "\"."));
        if (!research && !context.blocks.isEmpty()) messages.add(reference(context, mode));
        // Viewers cannot change anything, so they are never offered actions.
        if (("general".equals(mode) || "meeting".equals(mode)) && me.canEdit() && !Boolean.FALSE.equals(body.get("actions"))) {
            messages.add(Map.of("role", "system", "content", Prompts.ACTIONS + "\n\n" + workspaceIndex(me)));
        }
        messages.addAll(history);
        double temperature = "planner".equals(mode) || "components".equals(section) ? 0.2 : "review".equals(mode) || "docs".equals(mode) ? 0.25 : 0.4;
        return new Prepared(mode, provider, messages, temperature, conversationId, context.sources, section, retrieval, firstTurn, research ? context : null);
    }

    // ---- Task planning -------------------------------------------------------------------

    /** Propose subtasks with estimates and people for one task. Nothing is saved: the user reviews the proposal first. */
    @PostMapping("/tasks/{id}/plan")
    public Map<String, Object> planTask(CurrentUser me, @PathVariable String id) {
        me.requireEdit();
        Map<String, Object> task = TaskViews.find(jdbc, me, id);
        if (task.get("parentId") != null) throw new AiException(400, "A subtask cannot have its own subtasks");
        checkLimits(me);
        String[] preferred = preferredModel(me);
        AiClient.Resolved provider = ai.resolve(preferred[0], preferred[1]);

        Context context = new Context(16_000);
        open(me, context, "task", id);
        String title = String.valueOf(task.get("title")), description = String.valueOf(task.get("description"));
        addPassages(context, rag.search(me.workspaceId(), List.of(title + " " + description.substring(0, Math.min(600, description.length()))), 5, null, List.of("task:" + id)).hits(), title, 6000, 1500);

        LocalDate today = LocalDate.now(ZoneOffset.UTC), due = TaskFeatures.iso(task.get("date"));
        StringBuilder facts = new StringBuilder("Today is " + today + ". The task is due: " + (due == null ? "no date" : due) + ".\n\nExisting subtasks:\n");
        for (Map<String, Object> s : TaskViews.list(jdbc, me, " AND t.parent_id = ?", id)) facts.append("- ").append(s.get("title")).append(" [").append(s.get("status")).append("]\n");

        // Evidence for who should do what: open work, and what each person finished lately. Viewers cannot work on tasks.
        Map<String, List<String>> finished = new HashMap<>();
        for (Map<String, Object> t : jdbc.queryForList("""
                SELECT t.title, t.assignee_id FROM task t JOIN project p ON p.id = t.project_id
                WHERE p.workspace_id = ? AND t.assignee_id IS NOT NULL AND (t.done = TRUE OR t.status = 'Done') ORDER BY t.updated_at DESC LIMIT 200""", me.workspaceId())) {
            List<String> titles = finished.computeIfAbsent((String) t.get("assignee_id"), k -> new ArrayList<>());
            if (titles.size() < 6) titles.add(String.valueOf(t.get("title")));
        }
        facts.append("\nMembers:\n");
        Set<String> members = new HashSet<>();
        for (Map<String, Object> m : jdbc.queryForList("""
                SELECT u.id, u.display_name, COUNT(o.id) AS open_tasks, COALESCE(SUM(o.estimate_hours), 0) AS hours
                FROM workspace_member w JOIN app_user u ON u.id = w.user_id
                LEFT JOIN (SELECT t.id, t.assignee_id, t.estimate_hours FROM task t JOIN project p ON p.id = t.project_id
                    WHERE p.workspace_id = ? AND COALESCE(t.done, FALSE) = FALSE AND t.status <> 'Done'
                    AND NOT EXISTS (SELECT 1 FROM task s WHERE s.parent_id = t.id)) o ON o.assignee_id = u.id
                WHERE w.workspace_id = ? AND w.role <> 'VIEWER' GROUP BY u.id, u.display_name ORDER BY u.display_name LIMIT 50""", me.workspaceId(), me.workspaceId())) {
            String who = (String) m.get("id");
            members.add(who);
            facts.append("- ").append(who).append(" · ").append(m.get("display_name")).append(" · ").append(m.get("open_tasks")).append(" open tasks, ").append(m.get("hours")).append(" estimated hours");
            if (finished.containsKey(who)) facts.append(" · recently finished: ").append(String.join("; ", finished.get(who)));
            facts.append('\n');
        }

        String raw = ai.complete(provider, List.of(Map.of("role", "system", "content", Prompts.TASK_PLANNER),
            Map.of("role", "user", "content", "<context source=\"workspace facts\">\n" + facts + "</context>\n\n" + String.join("\n\n", context.blocks) + "\n\nBreak down the task “" + title + "”.")), 0.2, 2400, Duration.ofSeconds(90));
        JsonNode plan;
        try { plan = json.readTree(raw.substring(raw.indexOf('{'), raw.lastIndexOf('}') + 1)); }
        catch (RuntimeException | IOException e) { throw new AiException(502, "The AI did not return a usable plan. Please try again."); }

        // The model's output is only a suggestion, so every field is checked before the user sees it.
        List<Map<String, Object>> subtasks = new ArrayList<>();
        for (JsonNode s : plan.path("subtasks")) {
            String name = s.path("title").asText("").trim(), about = s.path("description").asText(""), who = s.path("assigneeId").asText("");
            if (name.isEmpty() || subtasks.size() == 12) continue;
            double hours = s.path("estimateHours").asDouble(0);
            LocalDate date = TaskFeatures.iso(s.path("date").asText(null));
            if (date != null && due != null && date.isAfter(due)) date = due;
            if (date != null && date.isBefore(today)) date = null;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("title", name.substring(0, Math.min(240, name.length())));
            out.put("description", about.substring(0, Math.min(4000, about.length())));
            out.put("estimateHours", hours > 0 ? Math.max(0.25, Math.min(200, Math.round(hours * 4) / 4.0)) : null);
            out.put("priority", TaskViews.PRIORITIES.stream().filter(p -> p.equalsIgnoreCase(s.path("priority").asText())).findFirst().orElse("Normal"));
            out.put("date", date == null ? null : date.toString());
            out.put("assigneeId", members.contains(who) ? who : null);
            out.put("why", members.contains(who) ? s.path("why").asText("") : "");
            subtasks.add(out);
        }
        if (subtasks.isEmpty()) throw new AiException(502, "The AI did not return a usable plan. Please try again.");
        return Map.of("subtasks", subtasks, "note", plan.path("note").asText(""));
    }

    // ---- Code editing --------------------------------------------------------------------

    private static final int MAX_CODE = 40_000;

    /** Propose exact edits to one code file. Nothing is saved: the user picks changes, then saves through the code API. */
    @PostMapping("/code-files/{id}/edit")
    public Map<String, Object> editCode(CurrentUser me, @PathVariable String id, @RequestBody Map<String, Object> body) {
        me.requireEdit();
        String instruction = body.get("instruction") instanceof String s ? s.trim() : "";
        if (instruction.isEmpty() || instruction.length() > 4000) throw new AiException(400, "Describe the change in 1 to 4000 characters");
        Map<String, Object> file = jdbc.queryForList("SELECT path, storage_key, size_bytes, code_project_id FROM code_file WHERE id = ? AND workspace_id = ? AND is_binary = FALSE", id, me.workspaceId())
            .stream().findFirst().orElseThrow(() -> new AiException(404, "File not found"));
        String tooLong = "This file is too long to edit with AI (the limit is " + MAX_CODE + " characters)";
        if (((Number) file.get("size_bytes")).longValue() > MAX_CODE * 4L) throw new AiException(400, tooLong);
        String path = String.valueOf(file.get("path")), key = String.valueOf(file.get("storage_key")), content = rag.readBlob(key);
        if (content.length() > MAX_CODE) throw new AiException(400, tooLong);
        if (content.isEmpty() && ((Number) file.get("size_bytes")).longValue() > 0 || content.indexOf('\uFFFD') >= 0) throw new AiException(400, "This file could not be read as UTF-8 text, so editing it here could damage it");
        checkLimits(me);
        String[] preferred = preferredModel(me);
        AiClient.Resolved provider = ai.resolve(preferred[0], preferred[1]);

        // Related code from the same project, so the change fits what already exists.
        Context context = new Context(8000);
        String home = "/code/" + file.get("code_project_id") + "?";
        String query = path + " " + instruction.substring(0, Math.min(600, instruction.length()));
        addPassages(context, rag.search(me.workspaceId(), List.of(query), 12, List.of("code-file"), List.of("code-file:" + id)).hits().stream()
            .filter(h -> h.chunk().link.startsWith(home)).limit(5).toList(), query, 8000, 2000);

        List<Map<String, String>> messages = new ArrayList<>(List.of(Map.of("role", "system", "content", Prompts.CODE_EDITOR),
            Map.of("role", "user", "content", String.join("\n\n", context.blocks) + "\n\n<file path=\"" + path + "\">\n" + content.replace("\r\n", "\n") + "\n</file>\n\nChange to make: " + instruction)));
        String problem = "";
        for (int attempt = 0; attempt < 2; attempt++) {
            String raw = ai.complete(provider, messages, 0.1, 4000, Duration.ofSeconds(90));
            try {
                CodeEdits.Result result = CodeEdits.parse(raw, content);
                return Map.of("note", result.note(), "edits", result.edits(), "content", content, "base", key.substring(key.lastIndexOf('/') + 1));
            } catch (IllegalArgumentException e) {
                problem = e.getMessage();
                messages.add(Map.of("role", "assistant", "content", raw));
                messages.add(Map.of("role", "user", "content", problem + " Answer again with the NOTE line and every block."));
            }
        }
        throw new AiException(502, "The AI's change could not be placed in the file safely, so nothing was proposed. Try a smaller or more specific change.");
    }

    // ---- Endpoints -----------------------------------------------------------------------

    @GetMapping("/status")
    public Map<String, Object> status() { return ai.status(); }

    @PostMapping("/chat")
    public Map<String, Object> chat(CurrentUser me, @RequestBody Map<String, Object> body) {
        checkLimits(me);
        Prepared prepared = prepare(me, body);
        if (prepared.research() != null) research(me, prepared, step -> { }, () -> false);
        String text = ai.complete(prepared.provider(), prepared.messages(), prepared.temperature(), 2400, Duration.ofSeconds(120));
        if (prepared.conversationId() != null && !text.isEmpty()) {
            conversations.addMessage(prepared.conversationId(), "assistant", text, prepared.provider().label(), prepared.provider().model(), prepared.sources(), prepared.retrieval());
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("message", text);
        out.put("model", prepared.provider().model());
        out.put("provider", prepared.provider().label());
        out.put("sources", prepared.sources());
        out.put("retrieval", prepared.retrieval());
        out.put("conversationId", prepared.conversationId());
        return out;
    }

    /** Server-sent events: research steps, if any → meta → many delta frames → done (or error). */
    @PostMapping("/stream")
    public ResponseEntity<StreamingResponseBody> stream(CurrentUser me, @RequestBody Map<String, Object> body) {
        checkLimits(me);
        Prepared prepared = prepare(me, body);
        StreamingResponseBody stream = out -> {
            AtomicBoolean closed = new AtomicBoolean(false);
            StringBuilder text = new StringBuilder();
            if (prepared.research() != null) research(me, prepared, step -> send(out, "step", Map.of("text", step), closed), closed::get);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("conversationId", prepared.conversationId());
            meta.put("provider", prepared.provider().label());
            meta.put("providerId", prepared.provider().providerId());
            meta.put("model", prepared.provider().model());
            meta.put("sources", prepared.sources());
            meta.put("mode", prepared.mode());
            meta.put("section", prepared.section());
            meta.put("retrieval", prepared.retrieval());
            send(out, "meta", meta, closed);
            try {
                ai.stream(prepared.provider(), prepared.messages(), prepared.temperature(), 2400, Duration.ofSeconds(120), delta -> {
                    text.append(delta);
                    send(out, "delta", Map.of("text", delta), closed);
                }, closed::get);
                String messageId = null;
                if (prepared.conversationId() != null && !text.isEmpty()) {
                    messageId = conversations.addMessage(prepared.conversationId(), "assistant", text.toString(), prepared.provider().label(), prepared.provider().model(), prepared.sources(), prepared.retrieval());
                }
                if (body.get("architectureId") instanceof String designId && prepared.section() != null && !text.isEmpty()) {
                    architectures.saveGeneratedSection(me, designId, prepared.section(), text.toString(), prepared.provider().model());
                }
                Map<String, Object> done = new LinkedHashMap<>();
                done.put("messageId", messageId);
                done.put("length", text.length());
                send(out, "done", done, closed);
            } catch (AiException e) {
                // A brand-new conversation that never got an answer is not worth keeping.
                if (prepared.firstTurn() && text.isEmpty()) conversations.delete(prepared.conversationId());
                send(out, "error", Map.of("error", e.getMessage(), "status", e.status()), closed);
            }
        };
        return ResponseEntity.ok()
            .header(HttpHeaders.CONTENT_TYPE, "text/event-stream;charset=UTF-8")
            .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform")
            .header("X-Accel-Buffering", "no")
            .body(stream);
    }

    private void send(OutputStream out, String event, Object data, AtomicBoolean closed) {
        if (closed.get()) return;
        try {
            out.write(("event: " + event + "\ndata: " + json.writeValueAsString(data) + "\n\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
        } catch (IOException e) {
            closed.set(true); // the browser went away; stop pulling tokens from the provider
        }
    }

    // ---- Conversations (private to the local user) ----

    @GetMapping("/conversations")
    public List<Map<String, Object>> listConversations(CurrentUser me) { return conversations.list(me.workspaceId(), me.userId()); }

    @GetMapping("/conversations/{id}")
    public Map<String, Object> conversation(CurrentUser me, @PathVariable String id) {
        return conversations.find(me.workspaceId(), me.userId(), id).orElseThrow(() -> new AiException(404, "Conversation not found"));
    }

    @PatchMapping("/conversations/{id}")
    public Map<String, Object> updateConversation(CurrentUser me, @PathVariable String id, @RequestBody Map<String, Object> body) {
        if (conversations.summary(me.workspaceId(), me.userId(), id).isEmpty()) throw new AiException(404, "Conversation not found");
        if (body.get("title") instanceof String title) {
            if (title.isBlank() || title.length() > 120) throw new AiException(400, "Title must be between 1 and 120 characters");
            conversations.rename(id, title.trim());
        }
        if (body.get("pinned") instanceof Boolean pinned) conversations.pin(id, pinned);
        return conversations.summary(me.workspaceId(), me.userId(), id).orElseThrow();
    }

    @DeleteMapping("/conversations/{id}")
    public Map<String, Object> deleteConversation(CurrentUser me, @PathVariable String id) {
        if (conversations.summary(me.workspaceId(), me.userId(), id).isEmpty()) throw new AiException(404, "Conversation not found");
        conversations.delete(id);
        return Map.of("deleted", true);
    }

    @PatchMapping("/messages/{id}/feedback")
    public Map<String, Object> feedback(CurrentUser me, @PathVariable String id, @RequestBody Map<String, Object> body) {
        int rating = body.get("rating") instanceof Number n ? Integer.signum(n.intValue()) : 0;
        String note = body.get("note") instanceof String s && !s.isBlank() ? s.substring(0, Math.min(1000, s.length())) : null;
        if (!conversations.rate(me.workspaceId(), me.userId(), id, rating, note)) throw new AiException(404, "Answer not found");
        return Map.of("id", id, "feedback", rating);
    }

    /** Workspace-wide answer quality, so admins can review answers people marked unhelpful. */
    @GetMapping("/quality")
    public Map<String, Object> quality(CurrentUser me) {
        me.requireAdmin();
        return conversations.quality(me.workspaceId());
    }

    // ---- Workspace knowledge (RAG index) ----

    @GetMapping("/knowledge")
    public Map<String, Object> knowledge(CurrentUser me) {
        rag.sync(me.workspaceId(), false);
        return rag.status(me.workspaceId());
    }

    @PostMapping("/knowledge/reindex")
    public Map<String, Object> reindex(CurrentUser me, @RequestBody(required = false) Map<String, Object> body) {
        limiter.check("rag-reindex:" + me.workspaceId(), 6, 60_000);
        rag.sync(me.workspaceId(), true);
        if (body != null && Boolean.TRUE.equals(body.get("wait"))) rag.awaitEmbeddings(Duration.ofSeconds(120));
        return rag.status(me.workspaceId());
    }

    @GetMapping("/knowledge/search")
    public Map<String, Object> search(CurrentUser me, @RequestParam(defaultValue = "") String q, @RequestParam(defaultValue = "") String types, @RequestParam(defaultValue = "12") int limit) {
        limiter.check("rag-search:" + me.userId(), 120, 60_000);
        String query = q.trim();
        if (query.length() > 500) query = query.substring(0, 500);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", query);
        if (query.length() < 2) {
            out.put("results", List.of()); out.put("mode", "lexical"); out.put("tookMs", 0);
            return out;
        }
        List<String> typeList = Arrays.stream(types.split(",")).filter(RagService.TYPES::contains).toList();
        RagService.Result result = rag.search(me.workspaceId(), List.of(query), Math.max(1, Math.min(30, limit)), typeList, List.of());
        List<Map<String, Object>> results = new ArrayList<>();
        for (RagService.Hit hit : result.hits()) {
            RagService.Chunk c = hit.chunk();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", c.id); item.put("type", c.type); item.put("sourceId", c.sourceId); item.put("title", c.title);
            item.put("section", c.section == null || c.section.isBlank() ? null : c.section);
            item.put("location", c.location == null || c.location.isBlank() ? null : c.location);
            item.put("link", c.link); item.put("updatedAt", c.updatedAt == null || c.updatedAt.isBlank() ? null : c.updatedAt);
            item.put("snippet", TextTools.snippet(c.text, query, 320));
            item.put("score", Math.round(hit.score() * 1000) / 1000.0);
            Map<String, Object> signals = new LinkedHashMap<>();
            signals.put("lexical", hit.lexical() == null ? null : Math.round(hit.lexical() * 1000) / 1000.0);
            signals.put("semantic", hit.semantic() == null ? null : Math.round(hit.semantic() * 1000) / 1000.0);
            item.put("signals", signals);
            results.add(item);
        }
        out.put("mode", result.mode());
        out.put("tookMs", result.tookMs());
        out.put("indexed", Map.of("chunks", result.chunks(), "sources", result.sources()));
        out.put("results", results);
        return out;
    }
}
