
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.YearMonth;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Small, dependency-free Java API and static-file server for the PowerCut app. */
public class PowerCutServer {
    private static final int PORT = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
    private static final Manager manager;
    private static final AdminAccess adminAccess;
    static {
        try {
            manager = new Manager(Path.of("data"));
            adminAccess = new AdminAccess(Path.of("data"));
        }
        catch (IOException ex) { throw new ExceptionInInitializerError(ex); }
    }

    public static void main(String[] args) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", PORT), 0);
        server.createContext("/", PowerCutServer::handle);
        server.setExecutor(Executors.newCachedThreadPool());
        server.start();
        System.out.println("PowerCut Java server running at http://localhost:" + PORT);
        System.out.println("Data is saved in " + Path.of("data").toAbsolutePath());
    }

    private static void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        try {
            if (path.startsWith("/api/")) {
                handleApi(exchange, path, method);
            } else if (method.equals("GET")) {
                serveFile(exchange, path);
            } else {
                send(exchange, 405, "text/plain; charset=utf-8", "Method not allowed");
            }
        } catch (IllegalArgumentException ex) {
            sendJson(exchange, 400, "{\"error\":" + quote(ex.getMessage()) + "}");
        } catch (Exception ex) {
            ex.printStackTrace();
            sendJson(exchange, 500, "{\"error\":\"The server could not save this record.\"}");
        } finally {
            exchange.close();
        }
    }

    private static void handleApi(HttpExchange exchange, String path, String method) throws IOException {
        if (path.equals("/api/health") && method.equals("GET")) {
            sendJson(exchange, 200, "{\"status\":\"ok\",\"backend\":\"Java\"}");
            return;
        }
        if (path.equals("/api/active-members") && method.equals("GET")) {
            sendJson(exchange, 200, manager.activeMembersJson());
            return;
        }
        if (path.equals("/api/admin/login") && method.equals("POST")) {
            String token = adminAccess.login(text(readForm(exchange), "pin"));
            if (token == null) {
                sendJson(exchange, 401, "{\"error\":\"Incorrect admin PIN, or login is temporarily locked.\"}");
            } else {
                sendJson(exchange, 200, "{\"token\":" + quote(token) + ",\"expiresInSeconds\":28800}");
            }
            return;
        }
        if (path.equals("/api/state") && method.equals("GET")) {
            if (!adminAccess.isAuthorized(exchange)) {
                sendJson(exchange, 401, "{\"error\":\"Admin login is required.\"}");
                return;
            }
            sendJson(exchange, 200, manager.stateJson());
            return;
        }
        if (!adminAccess.isAuthorized(exchange)) {
            sendJson(exchange, 401, "{\"error\":\"Admin login is required.\"}");
            return;
        }
        if (!method.equals("POST")) {
            sendJson(exchange, 405, "{\"error\":\"Use GET or POST for this endpoint.\"}");
            return;
        }
        Map<String, String> form = readForm(exchange);
        switch (path) {
            case "/api/residents" -> manager.addResident(form);
            case "/api/residents/update" -> manager.updateResident(form);
            case "/api/outages" -> manager.addOutage(form);
            case "/api/runs" -> manager.addRun(form);
            case "/api/runs/update" -> manager.updateRun(form);
            case "/api/payments" -> manager.addPayment(form);
            case "/api/payments/delete" -> manager.deletePayment(form);
            case "/api/meter-readings" -> manager.saveMeterReading(form);
            case "/api/fuel" -> manager.addFuel(form);
            case "/api/fuel/update" -> manager.updateFuel(form);
            case "/api/maintenance" -> manager.addMaintenance(form);
            default -> {
                sendJson(exchange, 404, "{\"error\":\"API endpoint not found.\"}");
                return;
            }
        }
        sendJson(exchange, 200, manager.stateJson());
    }

    private static Map<String, String> readForm(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        Map<String, String> values = new LinkedHashMap<>();
        if (body.isBlank()) return values;
        for (String item : body.split("&")) {
            String[] parts = item.split("=", 2);
            String key = URLDecoder.decode(parts[0], StandardCharsets.UTF_8);
            String value = parts.length == 2 ? URLDecoder.decode(parts[1], StandardCharsets.UTF_8) : "";
            values.put(key, value);
        }
        return values;
    }

    private static void serveFile(HttpExchange exchange, String requestedPath) throws IOException {
        String cleanPath = requestedPath.equals("/") ? "/index.html" : requestedPath;
        Path root = Path.of("dist").toAbsolutePath().normalize();
        Path file = root.resolve(cleanPath.substring(1)).normalize();
        if (!file.startsWith(root) || !Files.isRegularFile(file)) {
            send(exchange, 404, "text/plain; charset=utf-8", "Not found");
            return;
        }
        String type = Files.probeContentType(file);
        if (type == null) type = "application/octet-stream";
        if (type.startsWith("text/") || type.equals("application/javascript")) type += "; charset=utf-8";
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        byte[] bytes = Files.readAllBytes(file);
        exchange.getResponseHeaders().set("Content-Type", type);
        exchange.sendResponseHeaders(200, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static void sendJson(HttpExchange exchange, int status, String json) throws IOException {
        send(exchange, status, "application/json; charset=utf-8", json);
    }

    private static void send(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.getResponseHeaders().set("Cache-Control", "no-store");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (char c : value.toCharArray()) {
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> { if (c < 0x20) out.append(String.format("\\u%04x", (int)c)); else out.append(c); }
            }
        }
        return out.append('"').toString();
    }

    private static String text(Map<String, String> form, String key) {
        return form.getOrDefault(key, "").trim();
    }

    private static String required(Map<String, String> form, String key, String label) {
        String value = text(form, key);
        if (value.isBlank()) throw new IllegalArgumentException(label + " is required.");
        return value;
    }

    private static double nonNegative(Map<String, String> form, String key, String label) {
        try {
            double value = Double.parseDouble(required(form, key, label));
            if (!Double.isFinite(value) || value < 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be zero or greater.");
        }
    }

    private static double positive(Map<String, String> form, String key, String label) {
        try {
            double value = Double.parseDouble(required(form, key, label));
            if (!Double.isFinite(value) || value <= 0) throw new NumberFormatException();
            return value;
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(label + " must be greater than zero.");
        }
    }

    private static String b64(String value) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private static String unb64(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }

    private static String safeCell(String s) { return b64(s == null ? "" : s); }

    private static String[] cells(String line) { return line.split(",", -1); }

    private static String number(String[] cells, int index, String fallback) {
        return index < cells.length ? cells[index] : fallback;
    }

    private static String decode(String[] cells, int index) {
        if (index >= cells.length || cells[index].isEmpty()) return "";
        return unb64(cells[index]);
    }

    /** Shared model base. Subclasses provide their own JSON representation. */
    private abstract static class BuildingRecord {
        final long id;

        BuildingRecord(long id) { this.id = id; }

        abstract String json();
    }

    private static final class Resident extends BuildingRecord {
        private final String name;
        private final String unit;
        private final String phone;
        private final String status;
        Resident(long id, String name, String unit, String phone, String status) {
            super(id); this.name = name; this.unit = unit; this.phone = phone; this.status = status;
        }
        @Override String json() { return "{\"id\":" + id + ",\"name\":" + quote(name) + ",\"unit\":" + quote(unit) + ",\"phone\":" + quote(phone) + ",\"status\":" + quote(status) + "}"; }
    }

    private static final class Outage extends BuildingRecord {
        private final String date; private final String off; private final String back; private final boolean generator;
        Outage(long id, String date, String off, String back, boolean generator) { super(id); this.date=date; this.off=off; this.back=back; this.generator=generator; }
        @Override String json() { return "{\"id\":"+id+",\"date\":"+quote(date)+",\"off\":"+quote(off)+",\"back\":"+quote(back)+",\"generator\":"+generator+"}"; }
    }

    private static final class GeneratorRun extends BuildingRecord {
        private final String date; private final String start; private final String end; private final double litres; private final double price;
        GeneratorRun(long id, String date, String start, String end, double litres, double price) { super(id); this.date=date; this.start=start; this.end=end; this.litres=litres; this.price=price; }
        long minutes() { return minutesBetween(start, end); }
        @Override String json() { return "{\"id\":"+id+",\"date\":"+quote(date)+",\"start\":"+quote(start)+",\"end\":"+quote(end)+",\"litres\":"+litres+",\"price\":"+price+"}"; }
    }

    private static final class FuelEntry extends BuildingRecord {
        private final String date;
        private final double litres;
        private final double price;

        FuelEntry(long id, String date, double litres, double price) {
            super(id); this.date = date; this.litres = litres; this.price = price;
        }

        @Override String json() {
            return "{\"id\":" + id + ",\"date\":" + quote(date) + ",\"litres\":" + litres + ",\"price\":" + price + "}";
        }
    }

    private static final class MeterReading extends BuildingRecord {
        private final long residentId;
        private final String month;
        private final double previousReading;
        private final double currentReading;

        MeterReading(long id, long residentId, String month, double previousReading, double currentReading) {
            super(id);
            this.residentId = residentId;
            this.month = month;
            this.previousReading = previousReading;
            this.currentReading = currentReading;
        }

        double unitsUsed() { return currentReading - previousReading; }

        @Override String json() {
            return "{\"id\":" + id + ",\"residentId\":" + residentId + ",\"month\":" + quote(month)
                + ",\"previousReading\":" + previousReading + ",\"currentReading\":" + currentReading
                + ",\"unitsUsed\":" + unitsUsed() + "}";
        }
    }

    private static final class MaintenanceRecord extends BuildingRecord {
        private final String date;
        private final String work;
        private final double cost;
        private final String nextDate;
        private final String notes;

        MaintenanceRecord(long id, String date, String work, double cost, String nextDate, String notes) {
            super(id);
            this.date = date;
            this.work = work;
            this.cost = cost;
            this.nextDate = nextDate;
            this.notes = notes;
        }

        @Override String json() {
            return "{\"id\":" + id + ",\"date\":" + quote(date) + ",\"work\":" + quote(work)
                + ",\"cost\":" + cost + ",\"nextDate\":" + quote(nextDate)
                + ",\"notes\":" + quote(notes) + "}";
        }
    }

    private static final class Payment extends BuildingRecord {
        private final long residentId; private final String date; private final double amount; private final String method;
        Payment(long id, long residentId, String date, double amount, String method) { super(id); this.residentId=residentId; this.date=date; this.amount=amount; this.method=method; }
        @Override String json() { return "{\"id\":"+id+",\"residentId\":"+residentId+",\"date\":"+quote(date)+",\"amount\":"+amount+",\"method\":"+quote(method)+"}"; }
    }

    private static long minutesBetween(String start, String end) {
        LocalTime a = LocalTime.parse(start), b = LocalTime.parse(end);
        long minutes = java.time.Duration.between(a, b).toMinutes();
        return minutes < 0 ? minutes + 24 * 60 : minutes;
    }

    /** Application rules and file-backed storage live here, separate from HTTP handling. */
    private static final class Manager {
        private final Path folder;
        private final List<Resident> residents = new ArrayList<>();
        private final List<Outage> outages = new ArrayList<>();
        private final List<GeneratorRun> runs = new ArrayList<>();
        private final List<FuelEntry> fuelEntries = new ArrayList<>();
        private final List<Payment> payments = new ArrayList<>();
        private final List<MeterReading> meterReadings = new ArrayList<>();
        private final List<MaintenanceRecord> maintenanceRecords = new ArrayList<>();
        private double fuel = 62, capacity = 100, fuelPrice = 115;

        Manager(Path folder) throws IOException { this.folder=folder; Files.createDirectories(folder); load(); }

        private void load() throws IOException {
            Path residentFile=folder.resolve("residents.csv");
            if (Files.exists(residentFile)) {
                for (String line:Files.readAllLines(residentFile)) { String[] c=cells(line); if(c.length>=5) residents.add(new Resident(Long.parseLong(c[0]),decode(c,1),decode(c,2),decode(c,3),decode(c,4))); }
            } else seed();
            Path outageFile=folder.resolve("outages.csv");
            if(Files.exists(outageFile)) for(String line:Files.readAllLines(outageFile)){String[] c=cells(line);if(c.length>=5)outages.add(new Outage(Long.parseLong(c[0]),decode(c,1),decode(c,2),decode(c,3),Boolean.parseBoolean(c[4])));}
            Path runFile=folder.resolve("runs.csv");
            if(Files.exists(runFile)) for(String line:Files.readAllLines(runFile)){String[] c=cells(line);if(c.length>=6)runs.add(new GeneratorRun(Long.parseLong(c[0]),decode(c,1),decode(c,2),decode(c,3),Double.parseDouble(c[4]),Double.parseDouble(c[5])));}
            Path paymentFile=folder.resolve("payments.csv");
            if(Files.exists(paymentFile)) for(String line:Files.readAllLines(paymentFile)){String[] c=cells(line);if(c.length>=5)payments.add(new Payment(Long.parseLong(c[0]),Long.parseLong(c[1]),decode(c,2),Double.parseDouble(c[3]),decode(c,4)));}
            Path fuelFile=folder.resolve("fuel.csv");
            if(Files.exists(fuelFile)) for(String line:Files.readAllLines(fuelFile)){String[] c=cells(line);if(c.length>=4)fuelEntries.add(new FuelEntry(Long.parseLong(c[0]),decode(c,1),Double.parseDouble(c[2]),Double.parseDouble(c[3])));}
            Path meterFile=folder.resolve("meter-readings.csv");
            if(Files.exists(meterFile)) for(String line:Files.readAllLines(meterFile)){String[] c=cells(line);if(c.length>=5)meterReadings.add(new MeterReading(Long.parseLong(c[0]),Long.parseLong(c[1]),c[2],Double.parseDouble(c[3]),Double.parseDouble(c[4])));}
            Path maintenanceFile=folder.resolve("maintenance.csv");
            if(Files.exists(maintenanceFile)) for(String line:Files.readAllLines(maintenanceFile)){String[] c=cells(line);if(c.length>=6)maintenanceRecords.add(new MaintenanceRecord(Long.parseLong(c[0]),decode(c,1),decode(c,2),Double.parseDouble(c[3]),decode(c,4),decode(c,5)));}
            Path settings=folder.resolve("settings.csv");
            if(Files.exists(settings)){String[] c=cells(Files.readString(settings).trim());if(c.length>=3){fuel=Double.parseDouble(c[0]);capacity=Double.parseDouble(c[1]);fuelPrice=Double.parseDouble(c[2]);}}
        }

        private void seed() throws IOException {
            String today=LocalDate.now().toString();
            residents.add(new Resident(1,"Nusrat Jahan","A-1","01712 345 678","Active"));
            residents.add(new Resident(2,"Tanvir Ahmed","A-2","01823 456 789","Active"));
            residents.add(new Resident(3,"Farhana Akter","B-1","01934 567 890","Active"));
            residents.add(new Resident(4,"Imran Hossain","B-2","01645 678 901","Active"));
            residents.add(new Resident(5,"Sadia Rahman","C-1","01556 789 012","Active"));
            residents.add(new Resident(6,"Mahmud Hasan","C-2","01367 890 123","Active"));
            outages.add(new Outage(11,today,"18:10","19:25",true));
            outages.add(new Outage(12,LocalDate.now().minusDays(1).toString(),"13:40","14:20",true));
            outages.add(new Outage(13,LocalDate.now().minusDays(2).toString(),"09:15","10:05",false));
            runs.add(new GeneratorRun(21,today,"18:10","19:25",3.4,115));
            runs.add(new GeneratorRun(22,LocalDate.now().minusDays(1).toString(),"13:40","14:20",1.9,115));
            payments.add(new Payment(31,1,today,450,"bKash"));
            payments.add(new Payment(32,2,LocalDate.now().minusDays(1).toString(),500,"Cash"));
            saveAll();
        }

        synchronized void addResident(Map<String,String> form) throws IOException {
            String name=required(form,"name","Resident name"), unit=required(form,"unit","Apartment number");
            if(residents.stream().anyMatch(r->r.unit.equalsIgnoreCase(unit))) throw new IllegalArgumentException("That apartment number is already registered.");
            residents.add(new Resident(nextId(),name,unit,text(form,"phone"),"Active")); saveAll();
        }
        synchronized void updateResident(Map<String,String> form) throws IOException {
            long id;
            try {
                id = Long.parseLong(required(form, "id", "Resident"));
            } catch (NumberFormatException ex) {
                throw new IllegalArgumentException("Choose a valid resident.");
            }

            int index = -1;
            for (int i = 0; i < residents.size(); i++) {
                if (residents.get(i).id == id) {
                    index = i;
                    break;
                }
            }
            if (index == -1) throw new IllegalArgumentException("Resident not found.");

            String name = required(form, "name", "Resident name");
            String unit = required(form, "unit", "Apartment number");
            if (residents.stream().anyMatch(r -> r.id != id && r.unit.equalsIgnoreCase(unit))) {
                throw new IllegalArgumentException("That apartment number is already registered.");
            }

            String phone = text(form, "phone");
            String status = required(form, "status", "Status");
            if (!status.equalsIgnoreCase("Active") && !status.equalsIgnoreCase("Inactive")) {
                throw new IllegalArgumentException("Status must be Active or Inactive.");
            }

            residents.set(index, new Resident(id, name, unit, phone,
                    status.equalsIgnoreCase("Inactive") ? "Inactive" : "Active"));
            saveAll();
        }
        synchronized void addOutage(Map<String,String> form) throws IOException {
            String date=required(form,"date","Date"), off=required(form,"off","Power-off time"), back=required(form,"back","Power-return time");
            LocalDate.parse(date); LocalTime.parse(off); LocalTime.parse(back);
            outages.add(new Outage(nextId(),date,off,back,"Yes".equalsIgnoreCase(text(form,"generator")))); saveAll();
        }

        synchronized void addRun(Map<String,String> form) throws IOException {
            String date=required(form,"date","Date"), start=required(form,"start","Start time"), end=required(form,"end","End time");
            LocalDate.parse(date); LocalTime.parse(start); LocalTime.parse(end);
            double litres=positive(form,"litres","Fuel used"), price=positive(form,"price","Price per litre");
            if(litres>fuel) throw new IllegalArgumentException("There is not enough fuel in the tank for this run.");
            runs.add(new GeneratorRun(nextId(),date,start,end,litres,price)); fuel-=litres; fuelPrice=price; saveAll();
        }

        synchronized void updateRun(Map<String,String> form) throws IOException {
            long id;
            try { id=Long.parseLong(required(form,"id","Generator run")); }
            catch(NumberFormatException ex) { throw new IllegalArgumentException("Choose a valid generator record."); }
            int index=-1;
            for(int i=0;i<runs.size();i++) if(runs.get(i).id==id){index=i;break;}
            if(index<0) throw new IllegalArgumentException("Generator record not found.");

            GeneratorRun old=runs.get(index);
            String date=required(form,"date","Date"), start=required(form,"start","Start time"), end=required(form,"end","End time");
            LocalDate.parse(date); LocalTime.parse(start); LocalTime.parse(end);
            double litres=positive(form,"litres","Fuel used"), price=positive(form,"price","Price per litre");
            double correctedFuel=fuel+old.litres-litres;
            if(correctedFuel<0) throw new IllegalArgumentException("The updated run would use more fuel than is available in the tank.");
            fuel=Math.min(capacity,correctedFuel);
            runs.set(index,new GeneratorRun(id,date,start,end,litres,price));
            saveAll();
        }

        synchronized void saveMeterReading(Map<String,String> form) throws IOException {
            long residentId;
            try { residentId=Long.parseLong(required(form,"residentId","Resident")); }
            catch(NumberFormatException ex) { throw new IllegalArgumentException("Choose a valid resident."); }
            if(residents.stream().noneMatch(r->r.id==residentId)) throw new IllegalArgumentException("Resident not found.");
            String month=required(form,"month","Billing month");
            YearMonth.parse(month);
            double previous=nonNegative(form,"previousReading","Previous meter reading");
            double current=nonNegative(form,"currentReading","Current meter reading");
            if(current<previous) throw new IllegalArgumentException("Current meter reading cannot be lower than the previous reading.");

            int index=-1;
            for(int i=0;i<meterReadings.size();i++) {
                MeterReading saved=meterReadings.get(i);
                if(saved.residentId==residentId && saved.month.equals(month)){index=i;break;}
            }
            long id=index>=0?meterReadings.get(index).id:nextId();
            MeterReading reading=new MeterReading(id,residentId,month,previous,current);
            if(index>=0) meterReadings.set(index,reading); else meterReadings.add(reading);
            saveAll();
        }

        synchronized void addMaintenance(Map<String,String> form) throws IOException {
            String date = required(form, "date", "Service date");
            LocalDate.parse(date);
            String work = required(form, "work", "Maintenance or repair");
            double cost = nonNegative(form, "cost", "Service cost");
            String nextDate = text(form, "nextDate");
            if (!nextDate.isBlank()) LocalDate.parse(nextDate);
            String notes = text(form, "notes");
            maintenanceRecords.add(new MaintenanceRecord(nextId(), date, work, cost, nextDate, notes));
            saveAll();
        }

        synchronized void addPayment(Map<String,String> form) throws IOException {
            long residentId;
            try { residentId=Long.parseLong(required(form,"residentId","Resident")); } catch(NumberFormatException ex){throw new IllegalArgumentException("Choose a valid resident.");}
            if(residents.stream().noneMatch(r->r.id==residentId)) throw new IllegalArgumentException("Resident not found.");
            String date=required(form,"date","Payment date"); LocalDate.parse(date);
            double amount=positive(form,"amount","Payment amount");
            payments.add(new Payment(nextId(),residentId,date,amount,required(form,"method","Payment method"))); saveAll();
        }

        synchronized void deletePayment(Map<String,String> form) throws IOException {
            long id;
            try { id=Long.parseLong(required(form,"id","Payment record")); }
            catch(NumberFormatException ex) { throw new IllegalArgumentException("Choose a valid payment record."); }
            boolean removed=payments.removeIf(payment -> payment.id==id);
            if(!removed) throw new IllegalArgumentException("Payment record not found.");
            saveAll();
        }

        synchronized void addFuel(Map<String,String> form) throws IOException {
            String date=text(form,"date");
            if(date.isBlank()) date=LocalDate.now().toString();
            LocalDate.parse(date);
            double litres=positive(form,"litres","Fuel added");
            double price=positive(form,"price","Price per litre");
            fuel=Math.min(capacity,fuel+litres);
            fuelPrice=price;
            fuelEntries.add(new FuelEntry(nextId(),date,litres,price));
            saveAll();
        }

        synchronized void updateFuel(Map<String,String> form) throws IOException {
            long id;
            try { id=Long.parseLong(required(form,"id","Fuel entry")); }
            catch(NumberFormatException ex) { throw new IllegalArgumentException("Choose a valid fuel record."); }
            int index=-1;
            for(int i=0;i<fuelEntries.size();i++) if(fuelEntries.get(i).id==id){index=i;break;}
            if(index<0) throw new IllegalArgumentException("Fuel record not found.");

            FuelEntry old=fuelEntries.get(index);
            String date=required(form,"date","Date");
            LocalDate.parse(date);
            double litres=positive(form,"litres","Fuel added");
            double price=positive(form,"price","Price per litre");
            double correctedFuel=fuel+litres-old.litres;
            if(correctedFuel<0) throw new IllegalArgumentException("The updated fuel record would make the tank balance negative.");
            fuel=Math.min(capacity,correctedFuel);
            fuelEntries.set(index,new FuelEntry(id,date,litres,price));
            if(index==fuelEntries.size()-1) fuelPrice=price;
            saveAll();
        }

        private long nextId() { return System.currentTimeMillis(); }
        private double totalCost() { return runs.stream().mapToDouble(r->r.litres*r.price).sum(); }
        private double totalFuelUsed() { return runs.stream().mapToDouble(r->r.litres).sum(); }
        private double totalPaid() { return payments.stream().mapToDouble(p->p.amount).sum(); }
        private double paidBy(long residentId) { return payments.stream().filter(p->p.residentId==residentId).mapToDouble(p->p.amount).sum(); }
        private double share() { long count=residents.stream().filter(r->r.status.equals("Active")).count(); return count==0?0:totalCost()/count; }
        private double unpaid() { return residents.stream().filter(r->r.status.equals("Active")).mapToDouble(r->Math.max(0,share()-paidBy(r.id))).sum(); }
        private long runMinutes() { return runs.stream().mapToLong(GeneratorRun::minutes).sum(); }

        /** Uses the abstract parent type; each subclass's overridden json() runs at runtime. */
        private List<String> recordJson(List<? extends BuildingRecord> records) {
            return records.stream().map(BuildingRecord::json).toList();
        }

        synchronized String stateJson() {
            return "{\"residents\":"+array(recordJson(residents))+
                ",\"outages\":"+array(recordJson(outages))+
                ",\"runs\":"+array(recordJson(runs))+
                ",\"fuelEntries\":"+array(recordJson(fuelEntries))+
                ",\"meterReadings\":"+array(recordJson(meterReadings))+
                ",\"maintenanceRecords\":"+array(recordJson(maintenanceRecords))+
                ",\"payments\":"+array(recordJson(payments))+
                ",\"fuel\":"+fuel+",\"fuelCapacity\":"+capacity+",\"fuelPrice\":"+fuelPrice+
                ",\"summary\":{\"totalCost\":"+totalCost()+",\"share\":"+share()+",\"unpaid\":"+unpaid()+",\"totalPaid\":"+totalPaid()+",\"fuelUsed\":"+totalFuelUsed()+",\"runMinutes\":"+runMinutes()+"}}";
        }

        synchronized String activeMembersJson() {
            double monthlyShare = share();
            List<String> active = residents.stream()
                .filter(r -> r.status.equalsIgnoreCase("Active"))
                .map(r -> {
                    String paymentStatus = paidBy(r.id) >= monthlyShare ? "Paid" : "Due";
                    return "{\"id\":" + r.id + ",\"name\":" + quote(r.name)
                        + ",\"paymentStatus\":" + quote(paymentStatus) + "}";
                })
                .toList();
            return array(active);
        }

        private String array(List<String> items) { return "["+String.join(",",items)+"]"; }

        private void saveAll() throws IOException {
            List<String> r=new ArrayList<>(); for(Resident x:residents)r.add(x.id+","+safeCell(x.name)+","+safeCell(x.unit)+","+safeCell(x.phone)+","+safeCell(x.status));
            List<String> o=new ArrayList<>(); for(Outage x:outages)o.add(x.id+","+safeCell(x.date)+","+safeCell(x.off)+","+safeCell(x.back)+","+x.generator);
            List<String> g=new ArrayList<>(); for(GeneratorRun x:runs)g.add(x.id+","+safeCell(x.date)+","+safeCell(x.start)+","+safeCell(x.end)+","+x.litres+","+x.price);
            List<String> f=new ArrayList<>(); for(FuelEntry x:fuelEntries)f.add(x.id+","+safeCell(x.date)+","+x.litres+","+x.price);
            List<String> m=new ArrayList<>(); for(MeterReading x:meterReadings)m.add(x.id+","+x.residentId+","+x.month+","+x.previousReading+","+x.currentReading);
            List<String> a=new ArrayList<>(); for(MaintenanceRecord x:maintenanceRecords)a.add(x.id+","+safeCell(x.date)+","+safeCell(x.work)+","+x.cost+","+safeCell(x.nextDate)+","+safeCell(x.notes));
            List<String> p=new ArrayList<>(); for(Payment x:payments)p.add(x.id+","+x.residentId+","+safeCell(x.date)+","+x.amount+","+safeCell(x.method));
            Files.write(folder.resolve("residents.csv"),r,StandardCharsets.UTF_8);
            Files.write(folder.resolve("outages.csv"),o,StandardCharsets.UTF_8);
            Files.write(folder.resolve("runs.csv"),g,StandardCharsets.UTF_8);
            Files.write(folder.resolve("fuel.csv"),f,StandardCharsets.UTF_8);
            Files.write(folder.resolve("meter-readings.csv"),m,StandardCharsets.UTF_8);
            Files.write(folder.resolve("maintenance.csv"),a,StandardCharsets.UTF_8);
            Files.write(folder.resolve("payments.csv"),p,StandardCharsets.UTF_8);
            Files.writeString(folder.resolve("settings.csv"),fuel+","+capacity+","+fuelPrice,StandardCharsets.UTF_8);
        }
    }

    /** PIN-based admin login; only salted hashes are written to disk. */
    private static final class AdminAccess {
        private static final int ITERATIONS = 150_000;
        private static final int SESSION_SECONDS = 8 * 60 * 60;
        private final Path credentialFile;
        private final SecureRandom random = new SecureRandom();
        private final Map<String, Long> sessions = new ConcurrentHashMap<>();
        private byte[] salt;
        private byte[] pinHash;
        private int failedAttempts;
        private long lockedUntil;

        AdminAccess(Path dataFolder) throws IOException {
            credentialFile = dataFolder.resolve("admin-credentials.txt");
            String configuredPin = System.getenv("ADMIN_PIN");
            if (configuredPin != null && !configuredPin.isBlank()) {
                if (configuredPin.length() < 8) throw new IOException("ADMIN_PIN must contain at least 8 characters.");
                setPin(configuredPin.toCharArray());
                saveCredentials();
                System.out.println("Admin PIN loaded from ADMIN_PIN environment variable.");
            } else if (Files.exists(credentialFile)) {
                loadCredentials();
            } else {
                String generatedPin = generatePin();
                setPin(generatedPin.toCharArray());
                saveCredentials();
                System.out.println("First-run admin PIN (save it now): " + generatedPin);
            }
        }

        synchronized String login(String pin) {
            long now = System.currentTimeMillis();
            sessions.entrySet().removeIf(entry -> entry.getValue() <= now);
            if (now < lockedUntil) return null;
            boolean correct = false;
            try { correct = MessageDigest.isEqual(pinHash, derive(pin.toCharArray(), salt)); }
            catch (GeneralSecurityException ex) { throw new IllegalStateException(ex); }
            if (!correct) {
                if (++failedAttempts >= 5) { lockedUntil = now + 15 * 60 * 1000L; failedAttempts = 0; }
                return null;
            }
            failedAttempts = 0;
            byte[] bytes = new byte[32];
            random.nextBytes(bytes);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
            sessions.put(token, now + SESSION_SECONDS * 1000L);
            return token;
        }

        boolean isAuthorized(HttpExchange exchange) {
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            if (header == null || !header.startsWith("Bearer ")) return false;
            String token = header.substring(7).trim();
            Long expiresAt = sessions.get(token);
            if (expiresAt == null) return false;
            if (expiresAt <= System.currentTimeMillis()) { sessions.remove(token); return false; }
            return true;
        }

        private void setPin(char[] pin) throws IOException {
            salt = new byte[16]; random.nextBytes(salt);
            try { pinHash = derive(pin, salt); }
            catch (GeneralSecurityException ex) { throw new IOException("Could not secure admin credentials.", ex); }
            finally { java.util.Arrays.fill(pin, '\0'); }
        }

        private byte[] derive(char[] pin, byte[] salt) throws GeneralSecurityException {
            PBEKeySpec spec = new PBEKeySpec(pin, salt, ITERATIONS, 256);
            try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded(); }
            finally { spec.clearPassword(); }
        }

        private String generatePin() {
            StringBuilder pin = new StringBuilder(12);
            for (int i = 0; i < 12; i++) pin.append(random.nextInt(10));
            return pin.toString();
        }

        private void saveCredentials() throws IOException {
            Files.write(credentialFile, List.of(Integer.toString(ITERATIONS),
                Base64.getEncoder().encodeToString(salt), Base64.getEncoder().encodeToString(pinHash)), StandardCharsets.UTF_8);
        }

        private void loadCredentials() throws IOException {
            List<String> lines = Files.readAllLines(credentialFile, StandardCharsets.UTF_8);
            if (lines.size() != 3 || Integer.parseInt(lines.get(0)) != ITERATIONS) {
                throw new IOException("Admin credential file is invalid. Set ADMIN_PIN to reset it.");
            }
            try {
                salt = Base64.getDecoder().decode(lines.get(1));
                pinHash = Base64.getDecoder().decode(lines.get(2));
            } catch (IllegalArgumentException ex) {
                throw new IOException("Admin credential file is invalid. Set ADMIN_PIN to reset it.", ex);
            }
        }
    }
}
