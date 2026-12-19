package com.app;

import io.javalin.Javalin;
import io.javalin.http.staticfiles.Location;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class App {
    private static final String DB_PATH = System.getenv().getOrDefault("DB_PATH", "/data/flashcards.db");
    private static final ConcurrentHashMap<String, AtomicLong> HTTP_REQUESTS = new ConcurrentHashMap<>();
    private static final double[] LATENCY_BUCKETS = {0.005, 0.01, 0.025, 0.05, 0.1, 0.25, 0.5, 1.0, 2.5, 5.0, 10.0};
    private static final String[] LATENCY_BUCKET_LABELS = {"0.005", "0.01", "0.025", "0.05", "0.1", "0.25", "0.5", "1", "2.5", "5", "10"};
    private static final AtomicLong[] LATENCY_BUCKET_COUNTS = new AtomicLong[LATENCY_BUCKETS.length];
    private static final AtomicLong LATENCY_COUNT = new AtomicLong(0);
    private static final AtomicLong LATENCY_SUM_NANOS = new AtomicLong(0);

    static {
        for (int i = 0; i < LATENCY_BUCKET_COUNTS.length; i++) {
            LATENCY_BUCKET_COUNTS[i] = new AtomicLong(0);
        }
        HTTP_REQUESTS.put("GET|/|500", new AtomicLong(0));
    }

    private static int getPort() {
        String raw = System.getenv().getOrDefault("PORT", "8010").trim();
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return 8010;
        }
    }

    private static Integer parseId(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Connection getConnection() throws SQLException {
        Connection conn = DriverManager.getConnection("jdbc:sqlite:" + DB_PATH);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA busy_timeout=5000;");
            return conn;
        } catch (SQLException e) {
            try {
                conn.close();
            } catch (SQLException suppressed) {
                e.addSuppressed(suppressed);
            }
            throw e;
        }
    }

    private static void initDb() {
        try {
            java.io.File file = new java.io.File(DB_PATH);
            if (file.getParentFile() != null) {
                file.getParentFile().mkdirs();
            }
            try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
                stmt.execute("PRAGMA journal_mode=WAL;");
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS cards (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        question TEXT NOT NULL,
                        answer TEXT NOT NULL,
                        category TEXT DEFAULT 'General',
                        mastered BOOLEAN DEFAULT 0
                    );
                """);
            }
        } catch (SQLException e) {
            throw new RuntimeException("Failed to initialize SQLite database at " + DB_PATH, e);
        }
    }

    private static boolean isDbReady() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT 1")) {
            return rs.next();
        } catch (SQLException e) {
            return false;
        }
    }

    private static String normalizeRoute(String path) {
        if (path == null || path.isEmpty() || "/".equals(path)) {
            return "/";
        }
        if ("/metrics".equals(path)) {
            return "/metrics";
        }
        if ("/health".equals(path)) {
            return "/health";
        }
        if ("/ready".equals(path)) {
            return "/ready";
        }
        if ("/api/cards".equals(path)) {
            return "/api/cards";
        }
        if (path.startsWith("/api/cards/") && path.endsWith("/toggle")) {
            return "/api/cards/{id}/toggle";
        }
        if (path.startsWith("/api/cards/")) {
            return "/api/cards/{id}";
        }
        return "/other";
    }

    private static void recordRequest(String method, String route, int statusCode, double durationSeconds) {
        if ("/metrics".equals(route) || "/health".equals(route) || "/ready".equals(route)) {
            return;
        }
        String key = method + "|" + route + "|" + statusCode;
        HTTP_REQUESTS.computeIfAbsent(key, k -> new AtomicLong(0)).incrementAndGet();
        double safeSeconds = Math.max(0.0, durationSeconds);
        for (int i = 0; i < LATENCY_BUCKETS.length; i++) {
            if (safeSeconds <= LATENCY_BUCKETS[i]) {
                LATENCY_BUCKET_COUNTS[i].incrementAndGet();
            }
        }
        LATENCY_COUNT.incrementAndGet();
        LATENCY_SUM_NANOS.addAndGet((long) (safeSeconds * 1_000_000_000.0));
    }

    private static double getProcessCpuSeconds() {
        java.lang.management.OperatingSystemMXBean osBean = ManagementFactory.getOperatingSystemMXBean();
        if (osBean instanceof com.sun.management.OperatingSystemMXBean sunOsBean) {
            long nanos = sunOsBean.getProcessCpuTime();
            if (nanos >= 0) {
                return nanos / 1_000_000_000.0;
            }
        }
        return 0.0;
    }

    private static long getResidentMemoryBytes() {
        try {
            List<String> lines = Files.readAllLines(Path.of("/proc/self/status"));
            for (String line : lines) {
                if (line.startsWith("VmRSS:")) {
                    String[] tokens = line.trim().split("\\s+");
                    if (tokens.length >= 2) {
                        return Long.parseLong(tokens[1]) * 1024L;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        MemoryMXBean memBean = ManagementFactory.getMemoryMXBean();
        return memBean.getHeapMemoryUsage().getUsed() + memBean.getNonHeapMemoryUsage().getUsed();
    }

    private static long getCardsCount() {
        try (Connection conn = getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) AS cnt FROM cards")) {
            if (rs.next()) {
                return rs.getLong("cnt");
            }
        } catch (SQLException ignored) {
        }
        return 0L;
    }

    private static String buildMetricsText() {
        StringBuilder sb = new StringBuilder();
        sb.append("# HELP app_http_requests_total Total HTTP requests handled\n");
        sb.append("# TYPE app_http_requests_total counter\n");
        for (Map.Entry<String, AtomicLong> entry : HTTP_REQUESTS.entrySet()) {
            String[] parts = entry.getKey().split("\\|", 3);
            sb.append("app_http_requests_total{method=\"").append(parts[0])
              .append("\",route=\"").append(parts[1])
              .append("\",status_code=\"").append(parts[2])
              .append("\"} ").append(entry.getValue().get()).append("\n");
        }

        sb.append("# HELP app_http_request_duration_seconds HTTP request latency in seconds\n");
        sb.append("# TYPE app_http_request_duration_seconds histogram\n");
        for (int i = 0; i < LATENCY_BUCKETS.length; i++) {
            sb.append("app_http_request_duration_seconds_bucket{le=\"").append(LATENCY_BUCKET_LABELS[i])
              .append("\"} ").append(LATENCY_BUCKET_COUNTS[i].get()).append("\n");
        }
        long totalCount = LATENCY_COUNT.get();
        double totalSum = LATENCY_SUM_NANOS.get() / 1_000_000_000.0;
        sb.append("app_http_request_duration_seconds_bucket{le=\"+Inf\"} ").append(totalCount).append("\n");
        sb.append("app_http_request_duration_seconds_sum ").append(String.format(Locale.US, "%.6f", totalSum)).append("\n");
        sb.append("app_http_request_duration_seconds_count ").append(totalCount).append("\n");

        sb.append("# HELP process_cpu_seconds_total Total user and system CPU time spent in seconds\n");
        sb.append("# TYPE process_cpu_seconds_total counter\n");
        sb.append("process_cpu_seconds_total ").append(String.format(Locale.US, "%.6f", getProcessCpuSeconds())).append("\n");

        sb.append("# HELP process_resident_memory_bytes Resident memory size in bytes\n");
        sb.append("# TYPE process_resident_memory_bytes gauge\n");
        sb.append("process_resident_memory_bytes ").append(getResidentMemoryBytes()).append("\n");

        long heapUsed = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
        sb.append("# HELP jvm_memory_heap_used_bytes JVM heap memory used in bytes\n");
        sb.append("# TYPE jvm_memory_heap_used_bytes gauge\n");
        sb.append("jvm_memory_heap_used_bytes ").append(heapUsed).append("\n");

        sb.append("# HELP flashcards_total Total flashcards in SQLite\n");
        sb.append("# TYPE flashcards_total gauge\n");
        sb.append("flashcards_total ").append(getCardsCount()).append("\n");

        return sb.toString();
    }

    public static void main(String[] args) {
        initDb();
        int port = getPort();

        Javalin app = Javalin.create(config -> {
            config.staticFiles.add("/static", Location.CLASSPATH);
            config.requestLogger.http((ctx, ms) -> {
                double seconds = (ms != null ? ms : 0f) / 1000.0;
                recordRequest(ctx.method().name(), normalizeRoute(ctx.path()), ctx.status().getCode(), seconds);
            });
        });

        app.get("/health", ctx -> ctx.json(Map.of("status", "ok")));

        app.get("/ready", ctx -> {
            if (isDbReady()) {
                ctx.json(Map.of("status", "ready", "db", "ok"));
            } else {
                ctx.status(503).json(Map.of("status", "unavailable", "db", "error"));
            }
        });

        app.get("/metrics", ctx -> {
            ctx.contentType("text/plain; version=0.0.4; charset=utf-8").result(buildMetricsText());
        });

        app.get("/api/cards", ctx -> {
            List<Object> list = new ArrayList<>();
            try (Connection conn = getConnection();
                 Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT * FROM cards ORDER BY id DESC")) {
                while (rs.next()) {
                    Map<String, Object> map = new HashMap<>();
                    map.put("id", rs.getInt("id"));
                    map.put("question", rs.getString("question"));
                    map.put("answer", rs.getString("answer"));
                    map.put("category", rs.getString("category"));
                    map.put("mastered", rs.getBoolean("mastered"));
                    list.add(map);
                }
            }
            ctx.json(list);
        });

        app.post("/api/cards", ctx -> {
            Map<?, ?> body = ctx.bodyAsClass(Map.class);
            String question = body == null ? "" : Objects.toString(body.get("question"), "").trim();
            String answer = body == null ? "" : Objects.toString(body.get("answer"), "").trim();
            String category = body == null ? "" : Objects.toString(body.get("category"), "").trim();
            String safeCategory = category.isEmpty() ? "General" : category;

            if (question.isEmpty() || answer.isEmpty()) {
                ctx.status(400).result("Question and answer are required");
                return;
            }

            try (Connection conn = getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                     "INSERT INTO cards (question, answer, category) VALUES (?, ?, ?)",
                     Statement.RETURN_GENERATED_KEYS)) {
                ps.setString(1, question);
                ps.setString(2, answer);
                ps.setString(3, safeCategory);
                ps.executeUpdate();
                int id = 0;
                try (ResultSet generatedKeys = ps.getGeneratedKeys()) {
                    if (generatedKeys.next()) {
                        id = generatedKeys.getInt(1);
                    }
                }
                Map<String, Object> created = new HashMap<>();
                created.put("id", id);
                created.put("question", question);
                created.put("answer", answer);
                created.put("category", safeCategory);
                created.put("mastered", false);
                ctx.status(201).json(created);
            }
        });

        app.patch("/api/cards/{id}/toggle", ctx -> {
            Integer id = parseId(ctx.pathParam("id"));
            if (id == null) {
                ctx.status(400).json(Map.of("error", "Invalid card id"));
                return;
            }
            try (Connection conn = getConnection();
                 PreparedStatement ps = conn.prepareStatement(
                     "UPDATE cards SET mastered = NOT mastered WHERE id = ?")) {
                ps.setInt(1, id);
                ps.executeUpdate();
                ctx.json(Map.of("success", true));
            }
        });

        app.delete("/api/cards/{id}", ctx -> {
            Integer id = parseId(ctx.pathParam("id"));
            if (id == null) {
                ctx.status(400).json(Map.of("error", "Invalid card id"));
                return;
            }
            try (Connection conn = getConnection();
                 PreparedStatement ps = conn.prepareStatement("DELETE FROM cards WHERE id = ?")) {
                ps.setInt(1, id);
                ps.executeUpdate();
                ctx.json(Map.of("message", "Deleted"));
            }
        });

        app.start(port);
    }
}