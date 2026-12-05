import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.function.Function;

/*
 * Community Relief Inventory & Volunteer Coordination System - TEAM A (Java back end)
 * ALL logic, data and classes live in this file. index.html is only the GUI.
 * Patterns: Proxy (role access), Factory Method (requests), Chain of Responsibility (verification)
 *
 * Run (JDK 11+), from the folder that contains both files:
 *     java ReliefServer.java            (or: javac ReliefServer.java  then  java ReliefServer)
 * Then open  http://localhost:8080
 */
public class ReliefServer {
    static final Map<String, ServiceProxy> SESSIONS = new HashMap<>();
    static final Json OK = obj("ok", true);

    public static void main(String[] args) throws Exception {
        int port = args.length > 0 ? Integer.parseInt(args[0]) : 8080;
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        server.createContext("/", ReliefServer::handle);
        server.start();
        System.out.println("Community Relief running at http://localhost:" + port + "  (Ctrl+C to stop)");
    }

    /* ---------- HTTP plumbing (synchronized: the in-memory DB is not thread-safe) ---------- */
    static synchronized void handle(HttpExchange ex) throws IOException {
        String path = ex.getRequestURI().getPath();
        try {
            if (!path.startsWith("/api/")) { serveHtml(ex); return; }
            Map<String, String> in = form(ex);
            if (path.equals("/api/login")) { send(ex, 200, login(in)); return; }
            ServiceProxy api = SESSIONS.get(ex.getRequestHeaders().getFirst("X-Token"));
            if (api == null) { send(ex, 401, obj("error", "Please log in")); return; }
            send(ex, 200, route(api, path, ex.getRequestMethod().equals("POST"), in));
        } catch (AccessDeniedException e) {
            send(ex, 403, obj("error", e.getMessage()));                       // Proxy said no
        } catch (RuntimeException e) {
            send(ex, 400, obj("error", e.getMessage() == null ? e.toString() : e.getMessage()));
        }
    }

    static Json login(Map<String, String> in) {
        ServiceProxy api = ServiceProxy.login(g(in, "username"), g(in, "password"));
        String token = UUID.randomUUID().toString();
        SESSIONS.put(token, api);
        List<String> can = new ArrayList<>();
        for (String action : ServiceProxy.NEEDS.keySet()) if (api.can(action)) can.add(action);
        return obj("token", token, "name", api.user.name, "role", api.user.role, "can", can);
    }

    static Object route(ServiceProxy api, String path, boolean post, Map<String, String> in) {
        switch (path) {
            case "/api/logout":
                SESSIONS.values().remove(api); return OK;
            case "/api/partners":
                if (post) { api.addPartner(g(in, "name"), g(in, "contact")); return OK; }
                return map(api.listPartners(), p -> obj("id", p.id, "name", p.name, "contact", p.contact, "status", p.status));
            case "/api/partners/toggle":
                api.togglePartner(g(in, "id")); return OK;
            case "/api/volunteers":
                if (post) { api.registerVolunteer(g(in, "name"), g(in, "availability")); return OK; }
                return map(api.listVolunteers(), v -> obj("id", v.id, "name", v.name, "availability", v.availability, "duty", v.duty));
            case "/api/volunteers/availability":
                api.updateAvailability(g(in, "id"), g(in, "availability")); return OK;
            case "/api/volunteers/duty":
                api.assignDuty(g(in, "id"), g(in, "duty")); return OK;
            case "/api/requests":
                if (post) {
                    RequestData d = new RequestData();
                    d.type = g(in, "type"); d.partnerId = g(in, "partnerId"); d.people = g(in, "people");
                    d.quantity = g(in, "quantity"); d.urgency = g(in, "urgency");
                    d.location = g(in, "location"); d.justification = g(in, "justification");
                    return reqJson(api.submitRequest(d));
                }
                return map(api.listRequests(), ReliefServer::reqJson);
            case "/api/requests/reverify":
                return reqJson(api.reverify(g(in, "id")));
            case "/api/log":
                return new ArrayList<>(DB.log);
            default:
                throw new IllegalArgumentException("Unknown endpoint " + path);
        }
    }

    static Json reqJson(Request r) {
        String partner = r.partnerId;
        for (Partner p : DB.partners) if (p.id.equals(r.partnerId)) partner = p.name;
        return obj("id", r.id, "type", r.type(), "partner", partner, "people", r.people, "quantity", r.quantity,
                "urgency", r.urgency, "location", r.location, "status", r.status, "reason", r.reason,
                "createdAt", r.createdAt, "trace", r.trace);
    }

    static void serveHtml(HttpExchange ex) throws IOException {
        Path p = Paths.get("index.html");
        if (!Files.exists(p)) { raw(ex, 404, "text/plain", "index.html must be in the folder you ran Java from".getBytes(StandardCharsets.UTF_8)); return; }
        raw(ex, 200, "text/html; charset=utf-8", Files.readAllBytes(p));
    }
    static void send(HttpExchange ex, int code, Object body) throws IOException {
        raw(ex, code, "application/json; charset=utf-8", val(body).getBytes(StandardCharsets.UTF_8));
    }
    static void raw(HttpExchange ex, int code, String type, byte[] b) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, b.length);
        try (OutputStream os = ex.getResponseBody()) { os.write(b); }
    }
    static Map<String, String> form(HttpExchange ex) throws IOException {
        String body = ex.getRequestMethod().equals("POST") ? new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8) : "";
        Map<String, String> m = new HashMap<>();
        for (String kv : body.split("&")) {
            if (kv.isEmpty()) continue;
            int i = kv.indexOf('=');
            m.put(URLDecoder.decode(i < 0 ? kv : kv.substring(0, i), "UTF-8"), i < 0 ? "" : URLDecoder.decode(kv.substring(i + 1), "UTF-8"));
        }
        return m;
    }
    static String g(Map<String, String> in, String key) { return in.getOrDefault(key, ""); }

    /* ---------- tiny JSON writer (no libraries needed) ---------- */
    static class Json { final String s; Json(String s) { this.s = s; } }
    static Json obj(Object... kv) {
        StringBuilder b = new StringBuilder("{");
        for (int i = 0; i < kv.length; i += 2) {
            if (i > 0) b.append(',');
            b.append(quote((String) kv[i])).append(':').append(val(kv[i + 1]));
        }
        return new Json(b.append('}').toString());
    }
    static <T> List<Json> map(List<T> list, Function<T, Json> f) {
        List<Json> out = new ArrayList<>();
        for (T t : list) out.add(f.apply(t));
        return out;
    }
    static String val(Object o) {
        if (o == null) return "null";
        if (o instanceof Json) return ((Json) o).s;
        if (o instanceof Number || o instanceof Boolean) return o.toString();
        if (o instanceof Object[]) o = Arrays.asList((Object[]) o);
        if (o instanceof Collection) {
            StringBuilder b = new StringBuilder("[");
            boolean first = true;
            for (Object x : (Collection<?>) o) { if (!first) b.append(','); first = false; b.append(val(x)); }
            return b.append(']').toString();
        }
        return quote(o.toString());
    }
    static String quote(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (char c : (s == null ? "" : s).toCharArray()) {
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': break;
                case '\t': b.append(' '); break;
                default: b.append(c);
            }
        }
        return b.append('"').toString();
    }
}

/* ===================== DATA MODEL (shared with Teams B & C) ===================== */
class User {
    String username, password, role, name, partnerId, volunteerId;
    User(String u, String p, String r, String n, String pid, String vid) {
        username = u; password = p; role = r; name = n; partnerId = pid; volunteerId = vid;
    }
}
class Partner {
    String id, name, contact, status = "Active";
    Partner(String id, String name, String contact, String status) { this.id = id; this.name = name; this.contact = contact; this.status = status; }
}
class Volunteer {
    String id, name, availability, duty = "none";
    Volunteer(String id, String name, String availability, String duty) { this.id = id; this.name = name; this.availability = availability; this.duty = duty; }
}
class DB {
    static int seq = 100;
    static String nid(String prefix) { return prefix + (++seq); }
    static List<User> users = new ArrayList<>();
    static List<Partner> partners = new ArrayList<>();
    static List<Volunteer> volunteers = new ArrayList<>();
    static List<Request> requests = new ArrayList<>();
    static List<String[]> log = new ArrayList<>();
    static {
        users.add(new User("coord", "1234", "coordinator", "Salma (Coordinator)", null, null));
        users.add(new User("partner", "1234", "partner", "Nile Shelter Aid rep", "P1", null));
        users.add(new User("warehouse", "1234", "warehouse", "Omar (Warehouse)", null, null));
        users.add(new User("donor", "1234", "donor", "Laila (Donor)", null, null));
        users.add(new User("volunteer", "1234", "volunteer", "Youssef (Volunteer)", null, "V1"));
        partners.add(new Partner("P1", "Nile Shelter Aid", "nile@example.org", "Active"));
        partners.add(new Partner("P2", "Delta Food Bank", "delta@example.org", "Active"));
        partners.add(new Partner("P3", "Old Harbor Group", "harbor@example.org", "Suspended"));
        volunteers.add(new Volunteer("V1", "Youssef", "Sat, Sun", "dispatch"));
        volunteers.add(new Volunteer("V2", "Mona", "Mon, Wed", "intake"));
    }
}

/* ===================== PATTERN 1: FACTORY METHOD (requests) ===================== */
class RequestData {                       // raw form input
    String type, partnerId, people, quantity, urgency, location, justification;
}
abstract class Request {                  // abstract Product
    String id = DB.nid("R"), partnerId, urgency, location, justification;
    String status = "Submitted", reason = "";
    String createdAt = new SimpleDateFormat("yyyy-MM-dd HH:mm").format(new Date());
    int people, quantity;
    List<String> trace = new ArrayList<>();

    Request(RequestData d) {
        partnerId = d.partnerId; urgency = d.urgency == null ? "" : d.urgency;
        location = d.location == null ? "" : d.location.trim();
        justification = d.justification == null ? "" : d.justification.trim();
        people = num(d.people); quantity = num(d.quantity);
    }
    static int num(String s) { try { return Integer.parseInt(s.trim()); } catch (Exception e) { return -1; } }
    abstract String type();
    abstract int maxPerPerson();
    List<String> missingFields() {
        List<String> m = new ArrayList<>();
        if (partnerId == null || partnerId.isEmpty()) m.add("partner");
        if (people <= 0) m.add("people (positive number)");
        if (quantity <= 0) m.add("quantity (positive number)");
        if (urgency.isEmpty()) m.add("urgency");
        return m;
    }
}
class FoodRequest extends Request {
    FoodRequest(RequestData d) { super(d); }
    String type() { return "Food"; }
    int maxPerPerson() { return 5; }
}
class HygieneRequest extends Request {
    HygieneRequest(RequestData d) { super(d); }
    String type() { return "Hygiene"; }
    int maxPerPerson() { return 3; }
}
class ShelterRequest extends Request {
    ShelterRequest(RequestData d) { super(d); }
    String type() { return "Shelter"; }
    int maxPerPerson() { return 1; }
    @Override List<String> missingFields() {          // shelter also needs a site
        List<String> m = super.missingFields();
        if (location.isEmpty()) m.add("location");
        return m;
    }
}
abstract class RequestCreator {                       // abstract Creator
    abstract Request factoryMethod(RequestData d);
    Request create(RequestData d) { return factoryMethod(d); }
}
class FoodRequestCreator extends RequestCreator { Request factoryMethod(RequestData d) { return new FoodRequest(d); } }
class HygieneRequestCreator extends RequestCreator { Request factoryMethod(RequestData d) { return new HygieneRequest(d); } }
class ShelterRequestCreator extends RequestCreator { Request factoryMethod(RequestData d) { return new ShelterRequest(d); } }

/* ===================== PATTERN 2: CHAIN OF RESPONSIBILITY (verification) ===================== */
abstract class Handler {
    private Handler next;
    Handler setNext(Handler h) { next = h; return h; }
    abstract String name();
    abstract String check(Request r);                 // returns null if OK, otherwise the rejection reason
    Request handle(Request r) {
        String error = check(r);
        if (error != null) {
            r.trace.add("[FAIL] " + name() + ": " + error);
            r.status = "Rejected"; r.reason = name() + ": " + error;
            return r;                                  // chain stops here
        }
        r.trace.add("[OK] " + name());
        if (next != null) return next.handle(r);       // pass to next handler
        r.status = "Approved"; r.reason = "Passed all verification steps";
        return r;
    }
}
class RequiredFieldsHandler extends Handler {
    String name() { return "Required fields"; }
    String check(Request r) {
        List<String> m = r.missingFields();
        return m.isEmpty() ? null : "missing or invalid: " + String.join(", ", m);
    }
}
class PartnerEligibilityHandler extends Handler {
    String name() { return "Partner eligibility"; }
    String check(Request r) {
        for (Partner p : DB.partners) if (p.id.equals(r.partnerId))
            return p.status.equals("Active") ? null : p.name + " is " + p.status;
        return "partner organization not found";
    }
}
class QuantityLimitHandler extends Handler {
    String name() { return "Quantity limit"; }
    String check(Request r) {
        int max = r.people * r.maxPerPerson();
        return r.quantity > max ? r.quantity + " exceeds the " + r.type() + " limit of " + max + " (" + r.maxPerPerson() + " per person)" : null;
    }
}
class UrgencyHandler extends Handler {
    String name() { return "Urgency check"; }
    String check(Request r) {
        if (!Arrays.asList("low", "medium", "high").contains(r.urgency)) return "unknown urgency level";
        if (r.urgency.equals("high") && r.justification.isEmpty()) return "high urgency needs a justification";
        return null;
    }
}

/* ===================== SERVICE INTERFACE + REAL SERVICE ===================== */
interface ReliefApi {
    Partner addPartner(String name, String contact);
    List<Partner> listPartners();
    void togglePartner(String id);
    Volunteer registerVolunteer(String name, String availability);
    List<Volunteer> listVolunteers();
    void updateAvailability(String id, String availability);
    void assignDuty(String id, String duty);
    Request submitRequest(RequestData data);
    List<Request> listRequests();
    Request reverify(String id);
}
class ReliefService implements ReliefApi {            // Real Subject
    static final Map<String, RequestCreator> CREATORS = new HashMap<>();
    static final Handler CHAIN = new RequiredFieldsHandler();
    static {
        CREATORS.put("Food", new FoodRequestCreator());
        CREATORS.put("Hygiene", new HygieneRequestCreator());
        CREATORS.put("Shelter", new ShelterRequestCreator());
        CHAIN.setNext(new PartnerEligibilityHandler()).setNext(new QuantityLimitHandler()).setNext(new UrgencyHandler());
    }
    private final User u;
    ReliefService(User u) { this.u = u; }

    public Partner addPartner(String name, String contact) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("Partner name is required");
        Partner p = new Partner(DB.nid("P"), name.trim(), contact, "Active");
        DB.partners.add(p); return p;
    }
    public List<Partner> listPartners() { return new ArrayList<>(DB.partners); }
    public void togglePartner(String id) {
        for (Partner p : DB.partners) if (p.id.equals(id)) p.status = p.status.equals("Active") ? "Suspended" : "Active";
    }
    public Volunteer registerVolunteer(String name, String availability) {
        if (name == null || name.trim().isEmpty()) throw new IllegalArgumentException("Volunteer name is required");
        Volunteer v = new Volunteer(DB.nid("V"), name.trim(), availability, "none");
        DB.volunteers.add(v); return v;
    }
    public List<Volunteer> listVolunteers() {
        List<Volunteer> out = new ArrayList<>();
        for (Volunteer v : DB.volunteers) if (!u.role.equals("volunteer") || v.id.equals(u.volunteerId)) out.add(v);
        return out;
    }
    public void updateAvailability(String id, String availability) {
        if (u.role.equals("volunteer") && !id.equals(u.volunteerId)) throw new IllegalStateException("You can only edit your own availability");
        for (Volunteer v : DB.volunteers) if (v.id.equals(id)) v.availability = availability;
    }
    public void assignDuty(String id, String duty) {
        for (Volunteer v : DB.volunteers) if (v.id.equals(id)) v.duty = duty;
    }
    public Request submitRequest(RequestData d) {
        if (u.role.equals("partner")) d.partnerId = u.partnerId;   // partners only file for themselves
        RequestCreator creator = CREATORS.get(d.type);
        if (creator == null) throw new IllegalArgumentException("Choose a request type");
        Request r = creator.create(d);                              // Factory Method
        DB.requests.add(0, r);
        return CHAIN.handle(r);                                     // Chain of Responsibility
    }
    public List<Request> listRequests() {
        List<Request> out = new ArrayList<>();
        for (Request r : DB.requests) if (!u.role.equals("partner") || u.partnerId.equals(r.partnerId)) out.add(r);
        return out;
    }
    public Request reverify(String id) {
        for (Request r : DB.requests) if (r.id.equals(id)) { r.trace.clear(); return CHAIN.handle(r); }
        throw new IllegalArgumentException("Request not found");
    }
}

/* ===================== PATTERN 3: PROXY (role-based access) ===================== */
class AccessDeniedException extends RuntimeException {
    AccessDeniedException(String msg) { super(msg); }
}
class ServiceProxy implements ReliefApi {
    static final Map<String, List<String>> PERMS = new HashMap<>();
    static final Map<String, String> NEEDS = new HashMap<>();
    static {
        PERMS.put("coordinator", Arrays.asList("managePartners", "viewPartners", "manageVolunteers", "viewVolunteers", "updateAvailability", "submitRequest", "viewRequests", "reverify"));
        PERMS.put("partner", Arrays.asList("submitRequest", "viewRequests"));
        PERMS.put("warehouse", Arrays.asList("viewPartners", "viewRequests"));
        PERMS.put("donor", Arrays.asList("viewPartners"));
        PERMS.put("volunteer", Arrays.asList("viewVolunteers", "updateAvailability"));
        NEEDS.put("addPartner", "managePartners"); NEEDS.put("listPartners", "viewPartners"); NEEDS.put("togglePartner", "managePartners");
        NEEDS.put("registerVolunteer", "manageVolunteers"); NEEDS.put("listVolunteers", "viewVolunteers");
        NEEDS.put("updateAvailability", "updateAvailability"); NEEDS.put("assignDuty", "manageVolunteers");
        NEEDS.put("submitRequest", "submitRequest"); NEEDS.put("listRequests", "viewRequests"); NEEDS.put("reverify", "reverify");
    }
    final User user;
    private final ReliefService real;
    private ServiceProxy(User user) { this.user = user; this.real = new ReliefService(user); }

    static ServiceProxy login(String username, String password) {   // authentication gate
        for (User u : DB.users) if (u.username.equals(username) && u.password.equals(password)) return new ServiceProxy(u);
        throw new IllegalArgumentException("Wrong username or password");
    }
    boolean can(String action) { return PERMS.get(user.role).contains(NEEDS.get(action)); }
    private void guard(String action) {
        boolean ok = can(action);
        if (!action.startsWith("list"))
            DB.log.add(0, new String[]{new SimpleDateFormat("HH:mm:ss").format(new Date()), user.username, user.role, action, ok ? "allowed" : "denied"});
        if (!ok) throw new AccessDeniedException("Access denied: role \"" + user.role + "\" cannot " + action);
    }
    public Partner addPartner(String n, String c) { guard("addPartner"); return real.addPartner(n, c); }
    public List<Partner> listPartners() { guard("listPartners"); return real.listPartners(); }
    public void togglePartner(String id) { guard("togglePartner"); real.togglePartner(id); }
    public Volunteer registerVolunteer(String n, String a) { guard("registerVolunteer"); return real.registerVolunteer(n, a); }
    public List<Volunteer> listVolunteers() { guard("listVolunteers"); return real.listVolunteers(); }
    public void updateAvailability(String id, String a) { guard("updateAvailability"); real.updateAvailability(id, a); }
    public void assignDuty(String id, String d) { guard("assignDuty"); real.assignDuty(id, d); }
    public Request submitRequest(RequestData d) { guard("submitRequest"); return real.submitRequest(d); }
    public List<Request> listRequests() { guard("listRequests"); return real.listRequests(); }
    public Request reverify(String id) { guard("reverify"); return real.reverify(id); }
}
