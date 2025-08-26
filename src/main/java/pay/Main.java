package pay;

import com.zaxxer.hikari.*;
import java.nio.file.*;
import java.util.*;
import javax.sql.DataSource;
import org.springframework.boot.*;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.http.*;
import org.springframework.scheduling.annotation.*;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

@SpringBootApplication
@EnableScheduling
public class Main {
    public static void main(String[] args) throws Exception { var context=SpringApplication.run(Main.class,args);
        if(Boolean.getBoolean("pay.probe")){
            try(context){
                var web=(org.springframework.boot.web.server.context.WebServerApplicationContext)context;
                Path signal=Path.of(".runtime","probe-"+testId()+"-"+ProcessHandle.current().pid());
                Files.writeString(signal,Integer.toString(web.getWebServer().getPort()),StandardOpenOption.CREATE_NEW);
                for(int i=0;i<1200 && !Files.exists(Path.of(signal+".stop"));i++) Thread.sleep(100);
            }
        } }

    static String testId(){
        var id=System.getProperty("pay.testId","");
        if(!id.matches("[0-9a-f]{32}")) throw new IllegalArgumentException();
        return id;
    }
    @Bean EmbeddedPostgres postgres() throws Exception {
        return Database.open(Path.of(".runtime",Boolean.getBoolean("pay.probe")?"test-"+testId():"data"));
    }
    @Bean HikariDataSource dataSource(EmbeddedPostgres pg) {
        var config=new HikariConfig();
        config.setDataSource(pg.getPostgresDatabase());
        config.setMaximumPoolSize(8);
        config.setConnectionTimeout(3000);
        return new HikariDataSource(config);
    }
    @Bean Payments payments(DataSource ds){return new Payments(ds);}
    @Bean Bus bus(){return new Bus();}
}

@RestController
@RequestMapping("/api")
class Console {
    final Payments p;
    final Bus bus;
    volatile String status="Starting";
    Console(Payments p,Bus bus){this.p=p;this.bus=bus;}
    @Scheduled(fixedDelay=1000)
    void publish(){
        try{bus.flush(p);status="Online";}catch(Exception e){status="Retrying";}
    }
    @GetMapping Map<String,Object> snapshot(@RequestParam(defaultValue="0") int offset,
            @RequestParam(defaultValue="100") int limit,@RequestParam(defaultValue="") String state,
            @RequestParam(defaultValue="") String q){
        return p.snapshot(status,offset,limit,state,q);
    }
    // Validate wire types before binding so decimal amounts and numeric enum ordinals cannot be coerced.
    private static <T> T decode(Map<String,Object> body,Class<T> type){
        body.forEach((field,value)->{
            if(field.equals("cents")||field.equals("expectedVersion")){
                if(!(value instanceof Integer||value instanceof Long))throw new IllegalArgumentException();
            }else if(!(value instanceof String))throw new IllegalArgumentException();
        });
        if(!(body.get("key") instanceof String key)||!UUID.fromString(key).toString().equalsIgnoreCase(key))
            throw new IllegalArgumentException();
        if(type==Payments.Review.class)Payments.Decision.valueOf((String)body.getOrDefault("decision",""));
        if(type==Payments.Charge.class)Payments.Scenario.valueOf((String)body.getOrDefault("scenario",""));
        return JSON.convertValue(body,type);
    }
    private static final tools.jackson.databind.json.JsonMapper JSON=tools.jackson.databind.json.JsonMapper.builder()
            .enable(tools.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();
    @PostMapping(value="/{id}/review",headers="X-Lab=local")
    Map<String,Object> review(@PathVariable UUID id,@RequestBody Map<String,Object> request){
        return p.review(id,decode(request,Payments.Review.class));
    }
    @PostMapping(value="/charge",headers="X-Lab=local")
    Map<String,Object> charge(@RequestBody Map<String,Object> request){return p.charge(decode(request,Payments.Charge.class));}
    @PostMapping(value="/{id}/refund",headers="X-Lab=local")
    Map<String,Object> refund(@PathVariable UUID id,@RequestBody Map<String,Object> request){return p.refund(id,decode(request,Payments.Refund.class));}
    @PostMapping(value="/{id}/callback",headers="X-Lab=local")
    Map<String,Object> callback(@PathVariable UUID id){return p.callback(id);}
    @GetMapping(value="/files/{name}",produces="text/csv")
    ResponseEntity<String> file(@PathVariable String name){
        String csv=p.export(name);
        return ResponseEntity.ok().header("Content-Disposition","attachment; filename="+name+".csv").body(csv);
    }
    record Settlement(String acquirer,String bank){}
    @PostMapping(value="/compare",headers="X-Lab=local")
    List<Payments.Difference> compare(@RequestBody Settlement pair){return p.reconcile(pair.acquirer(),pair.bank());}
    @PostMapping(value="/settlement",headers="X-Lab=local")
    Payments.Settlement settlement(@RequestBody Settlement pair){return p.settlement(pair.acquirer(),pair.bank());}
    @ExceptionHandler(Payments.Conflict.class) @ResponseStatus(HttpStatus.CONFLICT) void conflict(){}
    @ExceptionHandler({IllegalArgumentException.class,tools.jackson.core.JacksonException.class}) @ResponseStatus(HttpStatus.BAD_REQUEST) void invalid(){}
    @ExceptionHandler(org.springframework.dao.DataAccessException.class) @ResponseStatus(HttpStatus.SERVICE_UNAVAILABLE) void failed(){}
}
