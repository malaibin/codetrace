package air;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;
import org.springframework.dao.DataAccessResourceFailureException;
import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.io.*;

@SpringBootApplication
@RestController
public class Lab {
    public static void main(String[] args) { SpringApplication.run(Lab.class, args); }
    private final String service = System.getenv("SERVICE");
    private final String instance = System.getenv("HOSTNAME");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final MeterRegistry metrics;
    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(2)).build();

    public Lab(JdbcTemplate db, TransactionTemplate tx, MeterRegistry metrics) {
        this.db=db; this.tx=tx; this.metrics=metrics;
        metrics.counter("ct.ticket.calls");
        metrics.counter("ct.ticket.errors");
    }

    // Load an immutable compiled policy once per deployment. Each request keeps its own revision.
    record Release(String sha, int timeout, boolean app, boolean web, boolean hold) {}
    private Release current;
    synchronized Release running() throws Exception {
        String sha=Files.readString(Path.of("/releases/"+service)).trim();
        if(!sha.matches("[a-f0-9]{40}")) throw new IOException("invalid deployment");
        if(current==null || !current.sha.equals(sha)) {
            URL root=Path.of("/releases",sha).toUri().toURL();
            try(var loader=new URLClassLoader(new URL[]{root}, null)){
                Class<?> c=loader.loadClass("Policy");
                var issue=c.getMethod("autoIssue",String.class);
                current=new Release(sha,(int)c.getMethod("ticketReadTimeoutMs").invoke(null),
                    (boolean)issue.invoke(null,"APP"),(boolean)issue.invoke(null,"WEB"),
                    (boolean)c.getMethod("holdConnectionDuringLookup").invoke(null));
            }
        }
        return current;
    }
    record Request(String id, String channel, int delay, String trace, String parent) {
        Request child(String span){return new Request(id,channel,delay,trace,span);}
    }
    record Span(Request req, Release rev, String id, long start) {}
    Span start(Request q,String role) throws Exception {
        if(!role.equals(service) || !q.id.matches("HO[0-9]{12,20}") ||
           !Set.of("APP","WEB").contains(q.channel) || q.delay<100 || q.delay>2000 ||
           !q.trace.matches("[a-f0-9]{32}")) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return new Span(q,running(),UUID.randomUUID().toString().substring(0,8),System.nanoTime());
    }
    synchronized void event(Span s,String name,String detail) {
        Map<String,Object> row=new LinkedHashMap<>();
        row.put("ts",System.currentTimeMillis()); row.put("service",service); row.put("instance",instance);
        row.put("sha",s.rev.sha); row.put("order",s.req.id); row.put("trace",s.req.trace);
        row.put("span",s.id); row.put("parent",s.req.parent); row.put("event",name);
        row.put("ms",(System.nanoTime()-s.start)/1000000); row.put("detail",detail);
        try{
            Path p=Path.of("/logs/"+service+".jsonl");
            if(Files.exists(p) && Files.size(p)>8388608)
                Files.move(p,Path.of(p+".1"),StandardCopyOption.REPLACE_EXISTING);
            Files.writeString(p,json.writeValueAsString(row)+"\n",StandardOpenOption.CREATE,StandardOpenOption.APPEND);
        } catch(IOException e){throw new UncheckedIOException(e);}
    }
    HttpResponse<String> post(String url,Span s,int timeout) throws Exception {
        var r=HttpRequest.newBuilder(URI.create("http://"+url)).timeout(Duration.ofMillis(timeout))
          .header("Content-Type","application/json")
          .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(s.req.child(s.id)))).build();
        return client.send(r,HttpResponse.BodyHandlers.ofString());
    }
    void insert(Request q,String state,String number) {
        db.update("INSERT INTO records(oid,channel,state,ref,trace) VALUES (?,?,?,?,?)",
            q.id,q.channel,state,number,q.trace);
    }
    @PostMapping("/buy")
    String buy(@RequestBody Request q) throws Exception {
        Span s=start(q,"order");
        insert(q,"CREATED",null);
        event(s,"CREATED",q.channel);
        var response=post("payment:8080/pay",s,9000);
        if(response.statusCode()!=200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        return response.body();
    }
    @PostMapping("/pay")
    String pay(@RequestBody Request q) throws Exception {
        Span s=start(q,"payment");
        insert(q,"SUCCESS","P"+q.id);
        event(s,"CAPTURED","CNY 880.00");
        var response=post("order:8080/callback",s,7000);
        if(response.statusCode()!=200) throw new ResponseStatusException(HttpStatus.BAD_GATEWAY);
        return response.body();
    }
    @PostMapping("/callback")
    String callback(@RequestBody Request q) throws Exception {
        Span s=start(q,"order");
        if(db.update("UPDATE records SET state='PAID' WHERE oid=? AND state='CREATED' AND trace=?",q.id,q.trace)!=1)
            throw new ResponseStatusException(HttpStatus.CONFLICT);
        event(s,"PAID",q.channel);
        if(!(q.channel.equals("APP")?s.rev.app:s.rev.web)){
            event(s,"CHANNEL_SKIPPED",q.channel);
            return "PAID";
        }
        event(s,"ISSUE_SENT","timeoutMs="+s.rev.timeout);
        metrics.counter("ct.ticket.calls").increment();
        String state,number=null;
        try {
            var result=post("ticket:8080/issue",s,s.rev.timeout);
            if(result.statusCode()==200) {
                state="ISSUED"; number=result.body();
            } else {
                metrics.counter("ct.ticket.errors").increment();
                state="ISSUE_FAILED"; event(s,"DOWNSTREAM_ERROR","HTTP "+result.statusCode());
            }
        } catch(HttpTimeoutException e){
            state="ISSUE_UNKNOWN"; event(s,"READ_TIMEOUT","HttpTimeoutException");
        } catch(IOException e){
            state="ISSUE_UNKNOWN"; event(s,"IO_ERROR",e.getClass().getSimpleName());
        }
        db.update("UPDATE records SET state=?,ref=? WHERE oid=?",state,number,q.id);
        event(s,"WRITEBACK",state);
        return state;
    }
    @PostMapping("/issue")
    String issue(@RequestBody Request q) throws Exception {
        Span s=start(q,"ticket");
        event(s,"ISSUE_RECEIVED",q.channel);
        try {
            // Acquire a connection before issuing. This is a short, independent eligibility check.
            db.queryForObject("SELECT 1",Integer.class);
            Thread.sleep(q.delay);
            String ticket="781"+q.id.substring(2);
            db.update("INSERT INTO records(oid,channel,state,ref,trace) VALUES (?,?,'ISSUED',?,?) ON DUPLICATE KEY UPDATE oid=oid",
                q.id,q.channel,ticket,q.trace);
            event(s,"TICKET_SAVED","issued");
            return ticket;
        } catch(DataAccessResourceFailureException e){
            event(s,"CONNECTION_TIMEOUT",e.getClass().getSimpleName());
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
        }
    }
    void supplier(Span s) {
        event(s,"SUPPLIER_START","transaction="+s.rev.hold);
        try{Thread.sleep(3000);} catch(InterruptedException e){Thread.currentThread().interrupt();}
        event(s,"SUPPLIER_END","transaction="+s.rev.hold);
    }
    @PostMapping("/availability")
    String availability(@RequestBody Request q) throws Exception {
        Span s=start(q,"ticket");
        tx.executeWithoutResult(t->{
            db.queryForObject("SELECT 1",Integer.class);
            event(s,"SQL_DONE","availability");
            if(s.rev.hold) supplier(s);
        });
        event(s,"TX_END","availability");
        if(!s.rev.hold) supplier(s);
        return "OK";
    }
    @GetMapping("/version")
    Map<String,String> version() throws Exception {
        return Map.of("sha",running().sha,"instance",instance,"service",service);
    }
}
