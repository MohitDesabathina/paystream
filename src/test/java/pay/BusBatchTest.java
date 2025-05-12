package pay;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.nio.file.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import static org.junit.jupiter.api.Assertions.*;

class BusBatchTest {
    static EmbeddedPostgres pg;
    static com.zaxxer.hikari.HikariDataSource pool;
    static Payments payments;

    @BeforeAll static void init()throws Exception{
        pg=Database.open(Files.createTempDirectory(Path.of("target"),"bus"));
        pool=new com.zaxxer.hikari.HikariDataSource();
        pool.setDataSource(pg.getPostgresDatabase());
        payments=new Payments(pool);
    }

    @AfterAll static void close()throws Exception{
        if(pool!=null)pool.close();
        if(pg!=null)pg.close();
    }

    @BeforeEach void reset(){payments.db.execute("TRUNCATE ledger,payments,outbox,bank,acquirer");}

    private void enqueue(int count,int merchant){
        for(int i=0;i<count;i++)
            payments.charge(new Payments.Charge(UUID.randomUUID(),"shop-"+(merchant+i),100,Payments.Scenario.APPROVE));
    }

    @Test void changedPayloadRollsBackEntireAcknowledgement(){
        enqueue(1,1);
        var original=Bus.pending(payments);
        assertEquals(2,original.size());
        var event=original.getLast();
        payments.db.update("UPDATE outbox SET state='ALTERED' WHERE event=?",event.event());
        assertThrows(IllegalStateException.class,()->Bus.acknowledge(payments,original));
        assertEquals(2,Bus.pending(payments).size());
        payments.db.update("UPDATE outbox SET state=? WHERE event=?",event.state(),event.event());
        assertEquals(original,Bus.pending(payments));
    }

    @Test void laterCommitCannotBeAcknowledgedByEarlierSnapshot(){
        enqueue(1,1);
        var first=Bus.pending(payments);
        enqueue(1,2);
        assertEquals(2,Bus.acknowledge(payments,first));
        var second=Bus.pending(payments);
        assertEquals(2,second.size());
        assertTrue(Collections.disjoint(first,second));
        assertThrows(IllegalStateException.class,()->Bus.acknowledge(payments,first));
        assertEquals(second,Bus.pending(payments));
    }

    
}
