package com.trading.archive;

import com.mongodb.*;
import com.mongodb.client.*;
import com.mongodb.client.model.*;
import com.trading.model.Candle;
import org.bson.Document;

import javax.net.ssl.*;
import java.math.BigDecimal;
import java.nio.file.*;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.*;
import java.util.*;

import static com.mongodb.client.model.Filters.*;
import static com.trading.archive.StockHistory.ET;

/** Local, offline history only. No Spring bean or live market-data fallback. */
public final class HistoryArchive implements AutoCloseable {
    private final MongoClient client;
    private final MongoCollection<Document> bars;
    private final MongoCollection<Document> options;

    public static boolean isOption(String ticker) {
        return ticker.matches("[A-Z]{1,6}[0-9]{6}[CP][0-9]{8}");
    }

    private MongoCollection<Document> collection(String ticker) {
        return isOption(ticker) ? options : bars;
    }

    private MongoCollection<Document> selections() {
        return client.getDatabase("trading_history").getCollection("option_selections");
    }

    void saveSelection(String root, LocalDate day, BigDecimal open, List<String> contracts) {
        var data = new Document("root",root).append("day",day.toString())
                .append("open",open.toPlainString()).append("contracts",contracts);
        selections().updateOne(eq("_id",root+":"+day),new Document("$set",data),new UpdateOptions().upsert(true));
    }

    List<Document> selections(String root) {
        return selections().find(and(gte("_id",root+":"),lt("_id",root+";")))
                .sort(Sorts.descending("_id")).into(new ArrayList<>());
    }

    public List<String> selection(String root, LocalDate day) {
        var doc = selections().find(eq("_id",root+":"+day)).first();
        return doc == null ? List.of() : doc.getList("contracts",String.class);
    }

    /** Exact OCC expiry only. Exclude contracts with no stored M1 bars for this session. */
    public List<String> replayContracts(String root,LocalDate day,LocalDate expiry) {
        String prefix=root+expiry.format(java.time.format.DateTimeFormatter.ofPattern("yyMMdd",Locale.ROOT));
        var query=and(gte("_id",prefix+"C"),lt("_id",prefix+"Q"),eq("frame","M1"),eq("bucket",day.toString()));
        var result=new TreeSet<String>();
        for(var document:options.find(query).projection(new Document("ticker",1))) {
            String symbol=document.getString("ticker");
            if(symbol!=null && symbol.startsWith(prefix) && isOption(symbol)) result.add(symbol);
        }
        return List.copyOf(result);
    }

    private MongoCollection<Document> progress() {
        return client.getDatabase("trading_history").getCollection("eod_progress");
    }

    Set<String> checkpoints(LocalDate day) {
        var doc = progress().find(eq("_id",day.toString())).first();
        return doc == null ? Set.of() : new HashSet<>(doc.getList("done",String.class));
    }

    void checkpoint(LocalDate day, String key) {
        progress().updateOne(eq("_id",day.toString()), Updates.addToSet("done",key),
                new UpdateOptions().upsert(true));
    }

    public HistoryArchive() throws Exception {
        Path directory = Path.of(System.getProperty("user.home"), "DocumentDB");
        var env = StockHistory.settings(directory.resolve(".env"));
        var trust = KeyStore.getInstance(KeyStore.getDefaultType());
        trust.load(null);
        try (var pem = Files.newInputStream(directory.resolve("localhost.pem"))) {
            trust.setCertificateEntry("localhost", CertificateFactory.getInstance("X.509").generateCertificate(pem));
        }
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        var tls = SSLContext.getInstance("TLS");
        tls.init(null, managers.getTrustManagers(), null);
        client = MongoClients.create(MongoClientSettings.builder()
                .applyConnectionString(new ConnectionString("mongodb://127.0.0.1:10260/?directConnection=true&retryWrites=false&serverSelectionTimeoutMS=2000&connectTimeoutMS=1500&socketTimeoutMS=5000"))
                .credential(MongoCredential.createCredential(env.getProperty("USERNAME"), "admin",
                        env.getProperty("PASSWORD").toCharArray()))
                .applyToSslSettings(s -> s.enabled(true).context(tls).invalidHostNameAllowed(true))
                .build());
        options = client.getDatabase("trading_history").getCollection("option_bars");
        bars = client.getDatabase("trading_history").getCollection("stock_bars");
    }

    static String bucket(String frame, LocalDate date) {
        return switch (frame) {
            case "D", "W", "M", "Y" -> String.valueOf(date.getYear());
            case "M30", "M60", "M120", "M240" -> YearMonth.from(date).toString();
            default -> date.toString();
        };
    }

    static Document encode(Candle c) {
        return new Document("open", c.open().toPlainString()).append("high", c.high().toPlainString())
                .append("low", c.low().toPlainString()).append("close", c.close().toPlainString())
                .append("volume", c.volume());
    }

    static Candle decode(String ticker, Instant time, Document data) {
        return new Candle(ticker, time, new BigDecimal(data.getString("open")), new BigDecimal(data.getString("high")),
                new BigDecimal(data.getString("low")), new BigDecimal(data.getString("close")),
                data.get("volume", Number.class).longValue());
    }

    // Only set timestamps actually returned. A truncated window must never replace a whole day.
    void save(String ticker, String frame, List<Candle> series) {
        var groups = new TreeMap<String, Document>();
        for (var c : series) {
            var key = bucket(frame, c.timestamp().atZone(ET).toLocalDate());
            groups.computeIfAbsent(key, k -> new Document())
                    .put("bars.t" + c.timestamp().toEpochMilli(), encode(c));
        }
        List<WriteModel<Document>> writes = new ArrayList<>();
        groups.forEach((key, fields) -> {
            String id = ticker + ":" + frame + ":" + key;
            fields.append("ticker", ticker).append("frame", frame).append("bucket", key);
            writes.add(new UpdateOneModel<>(eq("_id", id), new Document("$set", fields),
                    new UpdateOptions().upsert(true)));
        });
        if (!writes.isEmpty()) collection(ticker).bulkWrite(writes);
    }

    /** Inclusive Eastern dates. Returns only available bars, in chronological order. */
    public List<Candle> read(String ticker, String frame, LocalDate from, LocalDate through) {
        if (through.isBefore(from)) throw new IllegalArgumentException("Reversed range");
        String prefix = ticker + ":" + frame + ":";
        var result = new ArrayList<Candle>();
        var query = and(gte("_id", prefix + bucket(frame, from)), lte("_id", prefix + bucket(frame, through)));
        for (var group : collection(ticker).find(query)) {
            group.get("bars", Document.class).forEach((key, value) -> {
                Instant time = Instant.ofEpochMilli(Long.parseLong(key.substring(1)));
                LocalDate day = time.atZone(ET).toLocalDate();
                if (!day.isBefore(from) && !day.isAfter(through))
                    result.add(decode(ticker, time, (Document)value));
            });
        }
        result.sort(Comparator.comparing(Candle::timestamp));
        return result;
    }

    LocalDate latest(String symbol, String frame) {
        String prefix = symbol + ":" + frame + ":";
        var doc = collection(symbol).find(and(gte("_id", prefix), lt("_id", prefix + ";")))
                .sort(Sorts.descending("_id")).first();
        if (doc == null) return null;
        return doc.get("bars", Document.class).keySet().stream()
                .mapToLong(k -> Long.parseLong(k.substring(1))).max().stream()
                .mapToObj(t -> Instant.ofEpochMilli(t).atZone(ET).toLocalDate()).findFirst().orElseThrow();
    }

    public void close() { client.close(); }
}
