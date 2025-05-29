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
    
    
    
    
    
    
}
