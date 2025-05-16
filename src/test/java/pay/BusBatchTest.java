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

    @Test @EnabledIfSystemProperty(named="full",matches="true")
    void batchAndRetry()throws Exception{
        try(var bus=new Bus()){
            enqueue(1,1);
            assertEquals(2,bus.flush(payments));
            enqueue(50,10);
            long start=System.nanoTime();
            for(var row:Bus.pending(payments)){
                bus.producer.send(row.wire()).get(10,TimeUnit.SECONDS);
                payments.db.update("UPDATE outbox SET sent=true WHERE seq=?",row.seq());
            }
            long sequential=System.nanoTime()-start;
            enqueue(51,100);
            start=System.nanoTime();
            assertEquals(100,bus.flush(payments));
            long batched=System.nanoTime()-start;
            System.out.printf(Locale.ROOT,"Kafka 100 events sequential=%.3f ms batched=%.3f ms%n",sequential/1e6,batched/1e6);
            var backlog=Bus.pending(payments);
            assertEquals(2,backlog.size());

            // Broker receives both writes, then the acknowledgement transaction fails.
            payments.db.execute("ALTER TABLE outbox ADD CONSTRAINT fail_ack CHECK (NOT sent OR seq<>"+
                    backlog.getLast().seq()+")");
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,()->bus.flush(payments));
            assertEquals(backlog,Bus.pending(payments));
            payments.db.execute("ALTER TABLE outbox DROP CONSTRAINT fail_ack");
            assertEquals(2,bus.flush(payments));
            assertEquals(0,bus.flush(payments));
            assertEquals(102,payments.db.queryForObject("SELECT count(*) FROM ledger",Integer.class));
        }
    }
}
