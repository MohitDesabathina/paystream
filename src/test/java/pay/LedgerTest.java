package pay;
import java.util.*;
import java.util.concurrent.*;
import java.nio.file.*;
import java.time.Duration;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static pay.Payments.*;
import static pay.Payments.Scenario.*;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.StringDeserializer;

class LedgerTest {
    static Payments p;
    static EmbeddedPostgres pg;
    static Path root;
    @BeforeAll static void start()throws Exception{
        root=Files.createTempDirectory(Path.of("target"),"p").toAbsolutePath();
        open();
    }
    static void open()throws Exception{
        pg=Database.open(root);p=new Payments(pg.getPostgresDatabase());
    }
    @AfterAll static void end()throws Exception{if(pg!=null)pg.close();}
    @BeforeEach void reset(){p.db.execute("TRUNCATE ledger,payments,outbox,bank,acquirer");}
    Charge request(Scenario scenario){return new Charge(UUID.randomUUID(),"shop-1",5000,scenario);}
    @Test void idempotent(){
        var c=request(DUPLICATE);
        assertEquals("CAPTURED",p.charge(c).get("state"));
        p.charge(c);p.callback(c.key());
        assertEquals(2,p.export("ledger").lines().count());
        assertThrows(Conflict.class,()->p.charge(new Charge(c.key(),"shop-2",5000,DUPLICATE)));
        assertThrows(IllegalArgumentException.class,()->new Charge(c.key(),"shop-1",0,TIMEOUT));
    }
    @Test void routing(){
        assertEquals("North > South",p.charge(request(TIMEOUT)).get("route"));
        assertEquals("DECLINED",p.charge(request(DECLINE)).get("state"));
        var c=request(UNCERTAIN);
        assertEquals("PENDING",p.charge(c).get("state"));
        assertEquals(1,p.reconcile(p.export("acquirer"),p.export("bank")).size());
        p.callback(c.key());
        assertTrue(p.reconcile(p.export("acquirer"),p.export("bank")).isEmpty());
    }
    @Test void held(){
        for(int i=0;i<5;i++)p.charge(request(APPROVE));
        assertEquals("VELOCITY",p.charge(request(APPROVE)).get("route"));
        assertEquals("AMOUNT",p.charge(new Charge(UUID.randomUUID(),"shop-2",500001,APPROVE)).get("route"));
    }
    @Test void race()throws Exception{
        var c=request(APPROVE);p.charge(c);
        try(var pool=Executors.newFixedThreadPool(4)){
            List<Future<Boolean>> results=new ArrayList<>();
            for(int i=0;i<6;i++)results.add(pool.submit(()->{
                try{p.refund(c.key(),new Refund(UUID.randomUUID(),3000));return true;}
                catch(Conflict e){return false;}
            }));
            int count=0;for(var f:results)if(f.get())count++;
            assertEquals(1,count);
        }
        var r=new Refund(UUID.randomUUID(),2000);
        assertEquals("REFUNDED",p.refund(c.key(),r).get("state"));
        assertEquals(5000L,p.refund(c.key(),r).get("refunded"));
    }
    @Test void files(){
        var c=request(APPROVE);p.charge(c);
        var a=p.export("acquirer");
        for(String bad:List.of(a+a.substring(a.indexOf('\n')+1),a.replace(",5000",",4900"),
                "operation,cents\n",a+UUID.randomUUID()+",1\n"))
            assertEquals(1,p.reconcile(a,bad).size());
        assertThrows(IllegalArgumentException.class,()->p.reconcile("bad",a));
    }
    @Test void rollback(){
        p.db.execute("ALTER TABLE bank ADD CONSTRAINT fault CHECK(false)");
        try{assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->p.charge(request(APPROVE)));}
        finally{p.db.execute("ALTER TABLE bank DROP CONSTRAINT fault");}
        for(var table:List.of("payments","acquirer","bank","ledger","outbox"))
            assertEquals(0,p.db.queryForObject("SELECT count(*) FROM "+table,Integer.class));
    }
    @Test void reopen()throws Exception{
        var c=request(APPROVE);p.charge(c);
        pg.close();open();
        assertEquals("CAPTURED",p.find(c.key()).get("state"));
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="full",matches="true")
    void events()throws Exception{
        var c=request(APPROVE);p.charge(c);
        try(var bus=new Bus();var consumer=new KafkaConsumer<String,String>(Map.of(
               "bootstrap.servers",bus.broker.getBrokersAsString(),"group.id","audit","auto.offset.reset","earliest"),
               new StringDeserializer(),new StringDeserializer())){
            consumer.subscribe(List.of(Bus.TOPIC));
            assertEquals(2,bus.flush(p)); assertEquals(0,bus.flush(p));
            List<String> states=new ArrayList<>();
            for(int i=0;i<15&&states.size()<2;i++)
                for(var rec:consumer.poll(Duration.ofSeconds(1)))states.add(rec.value().split(" ")[1]);
            assertEquals(List.of("PENDING","CAPTURED"),states);
        }
    }
    @Test @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="full",matches="true")
    void benchmark()throws Exception{
        p.db.execute("""
           INSERT INTO payments(id,merchant,cents,scenario,state,route)
           SELECT gen_random_uuid(),'shop-'||(i%100+1),i+10,'APPROVE','CAPTURED','North'
           FROM generate_series(1,5000)i;
           INSERT INTO ledger SELECT id,id,cents FROM payments;
           INSERT INTO bank SELECT op,cents FROM ledger;
           INSERT INTO acquirer SELECT op,cents FROM ledger
           """);
        var a=p.export("acquirer");var b=p.export("bank");
        var raw=new ArrayList<String>();
        raw.add("reconcile_ns");
        for(int i=0;i<55;i++){
            long start=System.nanoTime();
            var diff=p.reconcile(a,b);
            long taken=System.nanoTime()-start;
            assertTrue(diff.isEmpty());
            if(i>=5)raw.add(Long.toString(taken));
        }
        Files.write(Path.of("target","latency.csv"),raw);
    }
}
