import com.sun.net.httpserver.HttpServer;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Asks the started server what the apps ask it, at a fixed pace. A request that should have gone out at a moment is measured from that
 * moment, also when it had to wait: a slow server can't hide behind a slow asker. Made-up people only.
 *
 *   java Load.java a LABEL                     run A: one at a time, 50 times each, with the database's own times
 *   java Load.java run LABEL SECONDS LIST [two=FROM-TO:RATE] [directions=RATE] [at=SECOND:command]...
 *   java Load.java ramp                        how many list pages a second this machine holds; written to ramp.txt
 *   java Load.java first                       the first page, once, right after the database restarted
 *   java Load.java google                      stands in for Google's routes
 *   java Load.java jpeg FILE
 */
public class Load {
    static final String[] BASES = System.getenv().getOrDefault("BASES", "http://127.0.0.1:8080").split(",");
    static final String SECRET = System.getenv("JWT_SECRET");
    static final Random RND = new Random(7);
    static final HttpClient HTTP = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5))
            .executor(Executors.newVirtualThreadPerTaskExecutor()).build();
    static final ZoneId INDIA = ZoneId.of("Asia/Kolkata");
    static final Pattern NEXT = Pattern.compile("\"next\":\"([^\"]+)\"");
    static final Pattern START = Pattern.compile("\"startAt\":\"([^\"]+)\"");
    static final Pattern CODE = Pattern.compile("\"code\":\"([A-Z_0-9]+)\"");

    record Salon(int n, String id, String owner, String service, long price, String lat, String lng) { }
    record Hit(String what, double at, double ms, int status, String code, boolean retryAfter) { }
    record Cursor(String path, String next, int page) { }

    static final List<Salon> SALONS = new ArrayList<>();
    static List<Salon> HYD, PUNE;
    static final Queue<Hit> HITS = new ConcurrentLinkedQueue<>();
    static final BlockingQueue<Cursor> CURSORS = new LinkedBlockingQueue<>();
    static final Map<String, long[]> VERSIONS = new ConcurrentHashMap<>();
    static final AtomicInteger TURN = new AtomicInteger();
    static final Path BOOKERS = Path.of("bookers.txt"), CHANGES = Path.of("changes.txt");
    static final AtomicInteger BOOKER = new AtomicInteger(), CHANGE = new AtomicInteger();
    static long t0;

    public static void main(String[] a) throws Exception {
        if (a[0].equals("google")) { google(); return; }
        if (a[0].equals("jpeg")) { jpeg(a[1]); return; }
        for (String l : Files.readAllLines(Path.of("salons.tsv"))) {
            String[] f = l.split("\t");
            SALONS.add(new Salon(Integer.parseInt(f[0]), f[1], f[2], f[3], Long.parseLong(f[4]), f[5], f[6]));
        }
        HYD = SALONS.stream().filter(s -> s.n() <= 20000).toList();
        PUNE = SALONS.stream().filter(s -> s.n() > 20000).toList();
        // Each customer books once, each owner changes a price once, over all runs
        BOOKER.set(Files.exists(BOOKERS) ? Integer.parseInt(Files.readString(BOOKERS)) : 0);
        CHANGE.set(Files.exists(CHANGES) ? Integer.parseInt(Files.readString(CHANGES)) : 0);
        switch (a[0]) {
            case "a" -> runA(a[1]);
            case "first" -> first();
            case "ramp" -> ramp();
            default -> {
                double[] two = null;
                double directions = 0;
                Map<Integer, String> at = new TreeMap<>();
                for (int i = 4; i < a.length; i++) {
                    if (a[i].startsWith("two=")) {
                        String[] p = a[i].substring(4).split("[-:]");
                        two = new double[] {Double.parseDouble(p[0]), Double.parseDouble(p[1]), Double.parseDouble(p[2])};
                    } else if (a[i].startsWith("directions=")) {
                        directions = Double.parseDouble(a[i].substring(11));
                    } else if (a[i].startsWith("at=")) {
                        at.put(Integer.parseInt(a[i].substring(3, a[i].indexOf(':'))), a[i].substring(a[i].indexOf(':') + 1));
                    }
                }
                load(a[1], Integer.parseInt(a[2]), Double.parseDouble(a[3]), two, directions, at);
            }
        }
        Files.writeString(BOOKERS, "" + BOOKER.get());
        Files.writeString(CHANGES, "" + CHANGE.get());
        System.exit(0);
    }

    // ---------- the load ----------

    static void load(String label, int seconds, double lists, double[] two, double directions, Map<Integer, String> at) throws Exception {
        if (lists > 0) {
            fillCursors(Math.max(60, (int) (lists * 2)));
        }
        HITS.clear();
        Machine machine = new Machine();
        t0 = System.nanoTime();
        ExecutorService go = Executors.newVirtualThreadPerTaskExecutor();
        List<Thread> pace = new ArrayList<>();
        pace.add(pace(go, 5, 0, seconds, Load::book));
        pace.add(pace(go, 20, 0, seconds, Load::availability));
        pace.add(pace(go, 2, 0, seconds, Load::change));
        if (lists > 0) {
            pace.add(pace(go, lists * 0.60, 0, seconds, Load::firstPage));
            pace.add(pace(go, lists * 0.20, 0, seconds, Load::laterPage));
            pace.add(pace(go, lists * 0.13, 0, seconds, Load::filtered));
            pace.add(pace(go, lists * 0.07, 0, seconds, Load::search));
        }
        if (two != null) {
            pace.add(pace(go, two[2], two[0], two[1], Load::twoServices));
        }
        if (directions > 0) {
            pace.add(pace(go, directions, 0, seconds, Load::directions));
        }
        Thread events = Thread.startVirtualThread(() -> at.forEach((when, command) -> {
            sleepUntil(t0 + when * 1_000_000_000L);
            System.out.println("  second " + when + ": " + command + " " + sh(command));
            System.out.printf("  done at second %.1f%n", (System.nanoTime() - t0) / 1e9);
        }));
        for (Thread t : pace) {
            t.join();
        }
        go.shutdown();
        go.awaitTermination(40, TimeUnit.SECONDS);
        events.join();
        machine.stop();
        report(label, seconds, lists, machine);
        if (at.isEmpty()) {
            HITS.stream().filter(h -> h.ms() > 1000).sorted(Comparator.comparingDouble(Hit::at)).limit(20)
                    .forEach(h -> System.out.printf(Locale.ROOT, "  over 1 s: %s at second %.1f took %.0f ms%n", h.what(), h.at(), h.ms()));
        }
        if (two != null) {
            window("in the two-service minutes", two[0], two[1]);
            window("outside them", -1, two[0]);
        }
        if (!at.isEmpty()) {
            for (int s = 0; s < seconds; s += 15) {
                window("second " + s + " to " + (s + 15), s, s + 15);
            }
        }
    }

    static Thread pace(ExecutorService go, double perSecond, double from, double until, java.util.function.LongConsumer what) {
        return Thread.ofPlatform().start(() -> {
            Random r = new Random(Double.hashCode(perSecond));
            double t = from;
            while (true) {
                t += -Math.log(1 - r.nextDouble()) / perSecond;   // as people come: not evenly
                if (t >= until) {
                    return;
                }
                long due = t0 + (long) (t * 1e9);
                sleepUntil(due);
                go.execute(() -> what.accept(due));
            }
        });
    }

    static void sleepUntil(long due) {
        long left;
        while ((left = due - System.nanoTime()) > 0) {
            try {
                Thread.sleep(left / 1_000_000, (int) (left % 1_000_000));
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    static synchronized int rnd(int n) {
        return RND.nextInt(n);
    }

    static String customer(int n) {
        return token(id("cust", n), null, null);
    }

    static Salon any() {
        List<Salon> in = rnd(5) == 0 ? PUNE : HYD;
        return in.get(rnd(in.size()));
    }

    static String here() {
        Salon s = any();
        return String.format(Locale.ROOT, "/api/v1/salons/list?lat=%.5f&lng=%.5f", Double.parseDouble(s.lat()) + (rnd(100) - 50) / 1e4,
                Double.parseDouble(s.lng()) + (rnd(100) - 50) / 1e4);
    }

    static void firstPage(long due) {
        list("list first", here(), null, 1, due);
    }

    static void laterPage(long due) {
        Cursor c = CURSORS.poll();
        if (c == null) {
            list("list first", here(), null, 1, due);
        } else {
            list("list later", c.path(), c.next(), c.page() + 1, due);
        }
    }

    static final String[] FILTERS = {"&group=POCKET", "&group=MID", "&group=HIGHER", "&womenStaff=true", "&category=BEAUTY_PARLOUR",
            "&category=MENS_SALON&group=MID"};
    static final String[] WORDS = {"haircut", "facial", "keratin", "raju hair salon", "facal", "threading", "dreadlocks", "hair spa", "lakshmi",
            "hair color"};
    static final String[] TWO = {"haircut facial", "threading facial", "facial salon", "haircut threading waxing"};

    static void filtered(long due) {
        list("list tab/filter", here() + FILTERS[rnd(FILTERS.length)], null, 1, due);
    }

    static void search(long due) {
        list("list search", here() + "&q=" + enc(WORDS[rnd(WORDS.length)]), null, 1, due);
    }

    static void twoServices(long due) {
        list("two services", here() + "&q=" + enc(TWO[rnd(TWO.length)]), null, 1, due);
    }

    static String list(String what, String path, String next, int page, long due) {
        String body = ask(what, "GET", path + (next == null ? "" : "&cursor=" + enc(next)), customer(1 + rnd(20000)), null, due);
        Matcher m = NEXT.matcher(body == null ? "" : body);
        if (!m.find()) {
            return null;
        }
        if (page < 20 && CURSORS.size() < 5000 && !path.contains("&q=") && !path.contains("&group") && !path.contains("&category") && !path.contains("&women")) {
            CURSORS.add(new Cursor(path, m.group(1), page));
        }
        return m.group(1);
    }

    /** People who are already somewhere between page 1 and 19. */
    static void fillCursors(int walkers) throws Exception {
        CURSORS.clear();
        List<Cursor> ready = Collections.synchronizedList(new ArrayList<>());
        try (ExecutorService four = Executors.newFixedThreadPool(3)) {
            for (int i = 0; i < walkers; i++) {
                int pages = 1 + i % 19;
                four.execute(() -> {
                    String path = here();
                    String next = null;
                    for (int p = 1; p <= pages; p++) {
                        String n = list("warm", path, next, 99, System.nanoTime());
                        if (n == null) {
                            return;
                        }
                        next = n;
                    }
                    ready.add(new Cursor(path, next, pages));
                });
            }
        }
        CURSORS.clear();
        Collections.shuffle(ready, new Random(3));
        CURSORS.addAll(ready);
    }

    static String slots(String what, Salon s, String token, int day, long due) {
        return ask(what, "GET", "/api/v1/salons/" + s.id() + "/availability?services=" + s.service() + "&date="
                + LocalDate.now(INDIA).plusDays(day), token, null, due);
    }

    static void availability(long due) {
        slots("free times", any(), customer(1 + rnd(20000)), 1 + rnd(6), due);
    }

    static void book(long due) {
        int who = 1 + BOOKER.getAndIncrement() % 10000;
        Salon s = any();
        String token = customer(who);
        String body = slots("free times before booking", s, token, 2 + rnd(5), due);
        List<String> starts = new ArrayList<>();
        Matcher m = START.matcher(body == null ? "" : body);
        while (m.find()) {
            starts.add(m.group(1));
        }
        if (starts.isEmpty()) {
            HITS.add(new Hit("no free time", at(), 0, 0, null, false));
            return;
        }
        ask("booking", "POST", "/api/v1/bookings", token, "{\"salonId\":\"" + s.id() + "\",\"serviceIds\":[\"" + s.service() + "\"],\"startAt\":\""
                + starts.get(rnd(starts.size())) + "\"}", System.nanoTime());
    }

    static void change(long due) {
        Salon s = SALONS.get((CHANGE.getAndIncrement() * 37) % SALONS.size());
        ask("salon change", "PATCH", "/api/v1/salon/services/" + s.service(), token(s.owner(), s.id(), "OWNER"),
                "{\"version\":0,\"pricePaise\":" + (s.price() + 1000) + "}", due);
    }

    static void directions(long due) {
        Salon s = HYD.get(rnd(HYD.size()));
        ask("directions", "POST", "/api/v1/directions", customer(1 + rnd(2000)), String.format(Locale.ROOT,
                "{\"fromLat\":%.5f,\"fromLng\":%s,\"salonId\":\"%s\"}", Double.parseDouble(s.lat()) + 0.002, s.lng(), s.id()), due);
    }

    static double at() {
        return (System.nanoTime() - t0) / 1e9;
    }

    static String ask(String what, String method, String path, String token, String body, long due) {
        double started = (due - t0) / 1e9;
        try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(BASES[Math.floorMod(TURN.getAndIncrement(), BASES.length)] + path))
                    .timeout(Duration.ofSeconds(30)).header("Authorization", "Bearer " + token);
            if (body == null) {
                b.GET();
            } else {
                b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body));
                if (method.equals("POST") && path.endsWith("bookings")) {
                    b.header("Idempotency-Key", UUID.randomUUID().toString());
                }
            }
            HttpResponse<String> r = HTTP.send(b.build(), HttpResponse.BodyHandlers.ofString());
            Matcher c = r.statusCode() < 400 ? null : CODE.matcher(r.body());
            HITS.add(new Hit(what, started, (System.nanoTime() - due) / 1e6, r.statusCode(), c != null && c.find() ? c.group(1) : null,
                    r.headers().firstValue("Retry-After").isPresent()));
            return r.statusCode() < 300 ? r.body() : null;
        } catch (Exception e) {
            HITS.add(new Hit(what, started, (System.nanoTime() - due) / 1e6, -1, e.getClass().getSimpleName(), false));
            return null;
        }
    }

    // ---------- numbers ----------

    static double p(List<Double> sorted, double q) {
        return sorted.isEmpty() ? 0 : sorted.get(Math.min(sorted.size() - 1, (int) Math.ceil(q * sorted.size()) - 1));
    }

    static void report(String label, int seconds, double lists, Machine m) {
        System.out.printf(Locale.ROOT, "%n== %s: %d s, %.0f list pages a second asked, beside 5 bookings, 20 free times, 2 salon changes a second%n", label, seconds, lists);
        System.out.println("  " + m.said());
        table(h -> true);
    }

    static void window(String name, double from, double to) {
        System.out.println(" -- " + name);
        table(h -> h.at() >= from && h.at() < to);
    }

    static void table(java.util.function.Predicate<Hit> which) {
        System.out.printf("  %-26s %6s %7s %7s %7s %7s  %s%n", "", "count", "half", "95%", "99%", "slowest", "answers");
        Map<String, List<Hit>> by = new TreeMap<>();
        HITS.stream().filter(which).forEach(h -> by.computeIfAbsent(h.what(), k -> new ArrayList<>()).add(h));
        List<Hit> all = by.entrySet().stream().filter(e -> e.getKey().startsWith("list ")).flatMap(e -> e.getValue().stream()).toList();
        if (!all.isEmpty()) {
            by.put("ALL LIST PAGES", all);
        }
        by.forEach((k, v) -> {
            List<Double> ms = v.stream().filter(h -> h.status() >= 200 && h.status() < 300).map(Hit::ms).sorted().toList();
            Map<String, Integer> answers = new TreeMap<>();
            v.forEach(h -> answers.merge(h.status() + (h.code() == null ? "" : " " + h.code()) + (h.status() == 503 && !h.retryAfter() ? " (no Retry-After)" : ""), 1, Integer::sum));
            System.out.printf(Locale.ROOT, "  %-26s %6d %7.0f %7.0f %7.0f %7.0f  %s%n", k, v.size(), p(ms, .5), p(ms, .95), p(ms, .99), p(ms, 1), answers);
        });
    }

    /** How busy the machine and the server's connections are, looked at once a second. */
    static final class Machine {
        final List<Double> cpu = Collections.synchronizedList(new ArrayList<>());
        final List<Double> inUse = Collections.synchronizedList(new ArrayList<>());
        volatile boolean on = true;
        final Thread t = Thread.ofPlatform().start(() -> {
            long[] last = stat();
            while (on) {
                sleepUntil(System.nanoTime() + 1_000_000_000L);
                long[] now = stat();
                cpu.add(100.0 * (now[0] - last[0]) / Math.max(1, now[1] - last[1]));
                last = now;
                String n = sh("psql -Atc \"SELECT count(*) FROM pg_stat_activity WHERE usename = 'clozest_app' AND state <> 'idle'\"");
                if (n.matches("\\d+")) {
                    inUse.add(Double.parseDouble(n));
                }
            }
        });

        static long[] stat() {
            try {
                String[] f = Files.readAllLines(Path.of("/proc/stat")).get(0).trim().split("\\s+");
                long all = 0;
                for (int i = 1; i <= 8; i++) {
                    all += Long.parseLong(f[i]);
                }
                return new long[] {all - Long.parseLong(f[4]) - Long.parseLong(f[5]), all};
            } catch (Exception e) {
                return new long[] {0, 1};
            }
        }

        void stop() throws InterruptedException {
            on = false;
            t.join();
        }

        double busy() {
            return cpu.stream().mapToDouble(x -> x).average().orElse(0);
        }

        String said() {
            List<Double> u = inUse.stream().sorted().toList();
            return String.format(Locale.ROOT, "machine %.0f%% busy on average; connections in use: half the time %.0f, 95%% %.0f, most %.0f", busy(), p(u, .5),
                    p(u, .95), p(u, 1));
        }
    }

    static String sh(String command) {
        try {
            Process p = new ProcessBuilder("bash", "-c", command).redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            p.waitFor();
            return out;
        } catch (Exception e) {
            return e.toString();
        }
    }

    // ---------- how much this machine holds ----------

    static void ramp() throws Exception {
        double held = 0;
        for (double rate : new double[] {10, 20, 30, 45, 60, 80, 100, 125, 150}) {
            fillCursorsOnce(rate);
            HITS.clear();
            Machine m = new Machine();
            t0 = System.nanoTime();
            ExecutorService go = Executors.newVirtualThreadPerTaskExecutor();
            List<Thread> pace = List.of(pace(go, 5, 0, 25, Load::book), pace(go, 20, 0, 25, Load::availability), pace(go, 2, 0, 25, Load::change),
                    pace(go, rate * .6, 0, 25, Load::firstPage), pace(go, rate * .2, 0, 25, Load::laterPage),
                    pace(go, rate * .13, 0, 25, Load::filtered), pace(go, rate * .07, 0, 25, Load::search));
            for (Thread t : pace) {
                t.join();
            }
            go.shutdown();
            go.awaitTermination(40, TimeUnit.SECONDS);
            m.stop();
            List<Hit> lists = HITS.stream().filter(h -> h.what().startsWith("list ")).toList();
            List<Double> ms = lists.stream().filter(h -> h.status() == 200).map(Hit::ms).sorted().toList();
            long refused = lists.stream().filter(h -> h.status() != 200).count();
            boolean ok = p(ms, .95) < 150 && refused * 1000 <= lists.size() && m.busy() < 75;
            System.out.printf(Locale.ROOT, "  %4.0f a second: 95%% under %4.0f ms, %d of %d refused, %s -> %s%n", rate, p(ms, .95), refused, lists.size(), m.said(), ok ? "held" : "too much");
            if (!ok) {
                break;
            }
            held = rate;
        }
        Files.writeString(Path.of("ramp.txt"), "" + (int) held);
    }

    static void fillCursorsOnce(double rate) throws Exception {
        if (CURSORS.size() < 50) {
            fillCursors(60);
        }
    }

    // ---------- run A ----------

    static final double[][] POINTS = {{17.4483, 78.3915}, {17.4933, 78.3990}, {17.3850, 78.4867}, {17.4399, 78.4983}, {17.3616, 78.4747}, {17.5000, 78.5500},
            {17.4126, 78.4482}, {17.3457, 78.5522}, {17.5200, 78.3000}, {17.4300, 78.5600}};

    static void first() {
        t0 = System.nanoTime();
        ask("first page after a restart", "GET", place(0), customer(1), null, System.nanoTime());
        ask("the second", "GET", place(1), customer(2), null, System.nanoTime());
        table(h -> true);
    }

    static String place(int i) {
        return String.format(Locale.ROOT, "/api/v1/salons/list?lat=%.4f&lng=%.4f", POINTS[i % 10][0], POINTS[i % 10][1]);
    }

    static void runA(String label) throws Exception {
        System.out.printf("%n== A, %s: one at a time, 50 times each; the database's own time for the statements on salon_list (ms)%n", label);
        System.out.printf("  %-34s %8s %8s | %8s %8s  %s%n", "", "db mean", "db most", "all half", "all 95%", "answers");
        String p20 = null, p400 = null;
        String next = null;
        for (int p = 1; p < 400; p++) {
            next = list("walk", place(0), next, 99, System.nanoTime());
            if (p == 19) {
                p20 = next;
            }
            p400 = next;
        }
        List<String[]> asks = new ArrayList<>();
        asks.add(new String[] {"first page", ""});
        asks.add(new String[] {"tab 1", "&group=POCKET"});
        asks.add(new String[] {"tab 2", "&group=MID"});
        asks.add(new String[] {"tab 3", "&group=HIGHER"});
        asks.add(new String[] {"page 20", "@" + p20});
        asks.add(new String[] {"page 400", "@" + p400});
        asks.add(new String[] {"women on the staff", "&womenStaff=true"});
        for (String q : List.of("haircut", "keratin", "dreadlocks", "facal", "raju hair salon", "haircut facial", "threading facial", "facial salon",
                "haircut threading waxing", "xyzzyq")) {
            asks.add(new String[] {"\"" + q + "\"", "&q=" + enc(q)});
        }
        asks.add(new String[] {"\"hair salon\", tab open", "&group=MID&q=hair%20salon"});
        asks.add(new String[] {"count", "#"});
        asks.add(new String[] {"count \"facial\"", "#&q=facial"});
        asks.add(new String[] {"no city (at sea)", "!"});
        asks.add(new String[] {"a salon's page", "%"});
        asks.add(new String[] {"day board, one can't find it", "$"});
        for (String[] q : asks) {
            if (q[1].equals("@null")) {
                System.out.println("  " + q[0] + ": no such page");
                continue;
            }
            for (int i = 0; i < 6; i++) {
                one(q[1], i);   // the server's statements are prepared after five
            }
            sh("psql -qAtc 'SELECT pg_stat_statements_reset()'");
            HITS.clear();
            for (int i = 0; i < 50; i++) {
                one(q[1], i);
            }
            String db = sh("psql -Atc \"SELECT round((sum(total_exec_time) / 50)::numeric, 1) || ' ' || round(max(max_exec_time)::numeric, 1) || ' ' || "
                    + "round(sum(calls) / 50, 1) FROM pg_stat_statements s JOIN pg_roles r ON r.oid = s.userid WHERE r.rolname = 'clozest_app'"
                    + (q[1].startsWith("%") || q[1].startsWith("$") ? "" : " AND (query LIKE '%salon_list %' OR query LIKE '%salon_list_words%')") + "\"");
            String[] d = (db + " ? ? ?").split(" ");
            List<Double> ms = HITS.stream().filter(h -> h.status() == 200).map(Hit::ms).sorted().toList();
            Map<String, Integer> answers = new TreeMap<>();
            HITS.forEach(h -> answers.merge(h.status() + (h.code() == null ? "" : " " + h.code()), 1, Integer::sum));
            System.out.printf(Locale.ROOT, "  %-34s %8s %8s | %8.0f %8.0f  %s%n", q[0], d[0], d[1], p(ms, .5), p(ms, .95), answers + ", " + d[2] + " statements each");
        }
    }

    static void one(String how, int i) {
        t0 = t0 == 0 ? System.nanoTime() : t0;
        String who = customer(1 + rnd(20000));
        String path;
        if (how.startsWith("@")) {
            path = place(0) + "&cursor=" + enc(how.substring(1));
        } else if (how.startsWith("#")) {
            path = place(i).replace("/list?", "/list/count?") + how.substring(1);
        } else if (how.startsWith("!")) {
            path = "/api/v1/salons/list?lat=15.0&lng=71.0";
        } else if (how.startsWith("%")) {
            path = "/api/v1/salons/" + HYD.get(i * 7).id();
        } else if (how.startsWith("$")) {
            Salon s = SALONS.stream().filter(x -> x.n() == 1000).findFirst().orElseThrow();
            who = token(s.owner(), s.id(), "OWNER");
            path = "/api/v1/salon/day";
        } else {
            path = place(i) + how;
        }
        ask("a", "GET", path, who, null, System.nanoTime());
    }

    // ---------- stand-ins ----------

    static void google() throws Exception {
        HttpServer s = HttpServer.create(new InetSocketAddress("127.0.0.1", 8099), 0);
        s.createContext("/", x -> {
            x.getRequestBody().readAllBytes();
            byte[] b = "{\"routes\":[{\"distanceMeters\":300,\"duration\":\"240s\",\"polyline\":{\"encodedPolyline\":\"_p~iF~ps|U_ulLnnqC\"}}]}".getBytes();
            x.getResponseHeaders().add("Content-Type", "application/json");
            x.sendResponseHeaders(200, b.length);
            x.getResponseBody().write(b);
            x.close();
        });
        s.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        s.start();
    }

    static void jpeg(String file) throws Exception {
        BufferedImage i = new BufferedImage(1200, 900, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = i.createGraphics();
        for (int k = 0; k < 40; k++) {
            g.setColor(new Color(RND.nextInt(0xffffff)));
            g.fillOval(RND.nextInt(1100), RND.nextInt(800), 200, 200);
        }
        g.dispose();
        javax.imageio.ImageIO.write(i, "jpg", new File(file));
    }

    static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** As lt.id in seed1.sql. */
    static String id(String kind, int n) {
        try {
            String h = HexFormat.of().formatHex(MessageDigest.getInstance("MD5").digest(("lt-" + kind + "-" + n).getBytes(StandardCharsets.UTF_8)));
            return h.substring(0, 8) + "-" + h.substring(8, 12) + "-" + h.substring(12, 16) + "-" + h.substring(16, 20) + "-" + h.substring(20);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** As JwtService makes them, with this run's own throwaway secret. */
    static String token(String user, String shop, String role) {
        try {
            long now = System.currentTimeMillis() / 1000;
            String alg = SECRET.length() >= 64 ? "HS512" : SECRET.length() >= 48 ? "HS384" : "HS256";
            Base64.Encoder e = Base64.getUrlEncoder().withoutPadding();
            String text = e.encodeToString(("{\"alg\":\"" + alg + "\"}").getBytes()) + "." + e.encodeToString(("{\"sub\":\"" + user + "\",\"iat\":" + now
                    + ",\"exp\":" + (now + 900) + ",\"adm\":false,\"gen\":0" + (shop == null ? "" : ",\"shop\":\"" + shop + "\",\"role\":\"" + role + "\"")
                    + "}").getBytes());
            Mac mac = Mac.getInstance("HmacSHA" + alg.substring(2));
            mac.init(new SecretKeySpec(SECRET.getBytes(StandardCharsets.UTF_8), mac.getAlgorithm()));
            return text + "." + e.encodeToString(mac.doFinal(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception x) {
            throw new IllegalStateException(x);
        }
    }
}
