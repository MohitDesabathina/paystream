package pay;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.*;
import static org.junit.jupiter.api.Assertions.*;
import static pay.Payments.*;
import static pay.Payments.Decision.*;
import static pay.Payments.Scenario.*;

class ReviewTest {
    static Payments p;
    static EmbeddedPostgres pg;

    @BeforeAll static void start() throws Exception {
        pg=Database.open(Files.createTempDirectory(Path.of("target"),"review").toAbsolutePath());
        p=new Payments(pg.getPostgresDatabase());
    }
    @AfterAll static void stop() throws Exception {pg.close();}
    @BeforeEach void reset(){p.db.execute("TRUNCATE ledger,payments,outbox,bank,acquirer");}

    UUID held(Scenario scenario){
        var id=UUID.randomUUID();
        assertEquals("HELD",p.charge(new Charge(id,"shop-42",600000,scenario)).get("state"));
        return id;
    }
    Review decision(Decision action){return new Review(UUID.randomUUID(),action,"Synthetic test",0L);}
    Map<?,?> summary(){return (Map<?,?>)p.snapshot("Online",0,1,"","").get("summary");}

    @Test void replayAfterRefundAndPendingCallback(){
        var id=held(UNCERTAIN);
        var review=decision(RELEASE);
        assertEquals("PENDING",p.review(id,review).get("state"));
        assertEquals(1L,summary().get("mismatches"));
        assertEquals("North",p.find(id).get("route"));
        assertThrows(Conflict.class,()->p.refund(id,new Refund(UUID.randomUUID(),1)));
        assertEquals("CAPTURED",p.callback(id).get("state"));
        assertThrows(Conflict.class,()->p.refund(id,new Refund(UUID.randomUUID(),1,1L)));
        var refund=new Refund(UUID.randomUUID(),200,2L);
        p.refund(id,refund);
        assertEquals(200L,p.refund(id,refund).get("refunded"));
        assertEquals("PARTIAL",p.review(id,review).get("state"));
        assertThrows(Conflict.class,()->p.refund(id,new Refund(review.key(),1)));
        assertThrows(Conflict.class,()->p.review(id,new Review(review.key(),RELEASE,"Changed reason",0L)));
        assertEquals(true,summary().get("reconciled"));
        assertEquals(List.of("HELD","RELEASED","PENDING","CAPTURED","PARTIAL"),
                p.db.queryForList("SELECT state FROM outbox ORDER BY seq",String.class));
    }
    @Test void decisionsAndOriginalScenarios(){
        var id=held(APPROVE);
        assertThrows(IllegalArgumentException.class,()->new Review(UUID.randomUUID(),RELEASE,"  ",0L));
        assertThrows(Conflict.class,()->p.review(id,new Review(UUID.randomUUID(),RELEASE,"Stale",1L)));
        var reject=decision(REJECT);
        assertEquals("REJECTED",p.review(id,reject).get("state"));
        assertEquals("REJECTED",p.callback(id).get("state"));
        assertThrows(Conflict.class,()->p.review(id,decision(RELEASE)));
        var next=held(DECLINE);
        assertThrows(Conflict.class,()->p.review(next,reject));
        assertEquals("DECLINED",p.review(next,decision(RELEASE)).get("state"));
        assertEquals("North > South",p.review(held(TIMEOUT),decision(RELEASE)).get("route"));
        assertEquals("CAPTURED",p.review(held(DUPLICATE),decision(RELEASE)).get("state"));
        assertEquals(2L,summary().get("operations"));
    }
    @Test void concurrentReviewsCommitOneDecision()throws Exception{
        var id=held(APPROVE);
        try(var pool=Executors.newFixedThreadPool(2)){
            var tasks=new ArrayList<Future<Boolean>>();
            for(var action:Decision.values())tasks.add(pool.submit(()->{
                try{p.review(id,decision(action));return true;}
                catch(Conflict expected){return false;}
            }));
            assertNotEquals(tasks.get(0).get(),tasks.get(1).get());
        }
        var row=p.find(id);
        assertNotNull(row.get("reviewed_at"));
        assertEquals("AMOUNT",row.get("hold_rule"));
        assertEquals(row.get("decision").equals("RELEASE")?1L:0L,summary().get("operations"));
    }
    @Test void uncappedSummaryAndEqualNetMismatches(){
        p.db.execute("""
            INSERT INTO payments(id,merchant,cents,scenario,state,route)
            SELECT gen_random_uuid(),'shop-87',100,'APPROVE','CAPTURED','North'
            FROM generate_series(1,105);
            INSERT INTO ledger SELECT id,id,cents FROM payments;
            INSERT INTO bank SELECT op,cents FROM ledger;
            INSERT INTO acquirer SELECT op,cents FROM ledger
            """);
        var page=p.snapshot("Online",100,50,"CAPTURED","SHOP-87");
        assertEquals(105L,page.get("total"));
        assertEquals(5,((List<?>)page.get("items")).size());
        assertEquals(105L,summary().get("operations"));
        String file=p.export("bank");
        var result=p.settlement(file,file.replaceFirst(",100",",90").replaceFirst(",100",",110"));
        assertEquals(result.ledgerNet(),result.bankNet());
        assertEquals(103,result.matched());
        assertEquals(2,result.differences().size());
        assertThrows(IllegalArgumentException.class,()->p.snapshot("Online",0,101,"",""));
    }
}
