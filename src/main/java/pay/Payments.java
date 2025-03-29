package pay;

import java.util.*;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

final class Payments {
    enum Scenario { APPROVE, DECLINE, TIMEOUT, DUPLICATE, UNCERTAIN }
    record Charge(UUID key,String merchant,long cents,Scenario scenario){
        Charge {
            if(key==null||merchant==null||!merchant.matches("shop-[1-9][0-9]{0,3}")||
               cents<1||cents>100_000_000||scenario==null) throw new IllegalArgumentException();
        }
    }
    record Refund(UUID key,long cents,Long expectedVersion){
        Refund(UUID key,long cents){this(key,cents,null);}
        Refund {
            if(key==null||cents<1||cents>100_000_000||expectedVersion!=null&&expectedVersion<0)
                throw new IllegalArgumentException();
        }
    }
    enum Decision { RELEASE, REJECT }
    record Review(UUID key,Decision decision,String reason,Long expectedVersion){
        Review {
            if(key==null||decision==null||expectedVersion==null||expectedVersion<0||
                    reason==null||reason.chars().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException();
            reason=reason.strip();
            if(reason.length()<3||reason.length()>160)throw new IllegalArgumentException();
        }
    }
    static class Conflict extends RuntimeException {}
    final JdbcTemplate db;
    final TransactionTemplate tx;
    final TransactionTemplate reads;
    Payments(DataSource ds){
        db=new JdbcTemplate(ds);
        tx=new TransactionTemplate(new DataSourceTransactionManager(ds));
        tx.setTimeout(5);
        reads=new TransactionTemplate(tx.getTransactionManager());
        reads.setReadOnly(true);
        reads.setIsolationLevel(TransactionTemplate.ISOLATION_REPEATABLE_READ);
        db.execute("""
            CREATE TABLE IF NOT EXISTS payments(
              id uuid PRIMARY KEY, merchant text NOT NULL, cents bigint NOT NULL CHECK(cents>0),
              scenario text NOT NULL, state text NOT NULL, route text NOT NULL,
              refunded bigint NOT NULL DEFAULT 0 CHECK(refunded>=0 AND refunded<=cents),
              created timestamptz NOT NULL DEFAULT clock_timestamp());
            ALTER TABLE payments
              ADD COLUMN IF NOT EXISTS version bigint NOT NULL DEFAULT 0,
              ADD COLUMN IF NOT EXISTS hold_rule text,
              ADD COLUMN IF NOT EXISTS review_key uuid,
              ADD COLUMN IF NOT EXISTS reason text,
              ADD COLUMN IF NOT EXISTS decision text,
              ADD COLUMN IF NOT EXISTS reviewed_at timestamptz;
            UPDATE payments SET hold_rule=route WHERE state='HELD' AND hold_rule IS NULL;
            CREATE UNIQUE INDEX IF NOT EXISTS review_keys ON payments(review_key) WHERE review_key IS NOT NULL;
            CREATE INDEX IF NOT EXISTS newest ON payments(created DESC,id);
            CREATE INDEX IF NOT EXISTS velocity ON payments(merchant,created);
            CREATE TABLE IF NOT EXISTS ledger(
              op uuid PRIMARY KEY,payment uuid NOT NULL REFERENCES payments(id),cents bigint NOT NULL CHECK(cents<>0));
            CREATE TABLE IF NOT EXISTS acquirer(op uuid PRIMARY KEY,cents bigint NOT NULL);
            CREATE TABLE IF NOT EXISTS bank(op uuid PRIMARY KEY,cents bigint NOT NULL);
            CREATE TABLE IF NOT EXISTS outbox(
              seq bigserial PRIMARY KEY,event uuid UNIQUE NOT NULL,payment uuid NOT NULL REFERENCES payments(id),
              state text NOT NULL, sent boolean NOT NULL DEFAULT false);
            """);
    }
    private void serialize(){
        db.execute("SELECT pg_advisory_xact_lock(340034)");
    }
    Map<String,Object> find(UUID id){
        return db.queryForMap("SELECT * FROM payments WHERE id=?",id);
    }
    private void emit(UUID id,String state){
        db.update("INSERT INTO outbox(event,payment,state) VALUES(?,?,?)",UUID.randomUUID(),id,state);
    }
    private void record(UUID op,UUID payment,long amount,String state){
        db.update("INSERT INTO ledger VALUES (?,?,?)",op,payment,amount);
        db.update("INSERT INTO bank VALUES (?,?)",op,amount);
        db.update("UPDATE payments SET state=?,version=version+1 WHERE id=?",state,payment);
        emit(payment,state);
    }
    private boolean exists(String table,UUID id){
        return db.queryForObject("SELECT EXISTS(SELECT 1 FROM "+table+" WHERE "+
            (table.equals("payments")?"id":"op")+"=?)",Boolean.class,id);
    }
    private boolean used(UUID key){
        return db.queryForObject("""
            SELECT EXISTS(SELECT FROM payments WHERE id=? OR review_key=?)
                OR EXISTS(SELECT FROM ledger WHERE op=?)
                OR EXISTS(SELECT FROM acquirer WHERE op=?)
                OR EXISTS(SELECT FROM bank WHERE op=?)
            """,Boolean.class,key,key,key,key,key);
    }
    Map<String,Object> charge(Charge c){
        return tx.execute(status->{
            serialize();
            if(exists("payments",c.key)){
                var row=find(c.key);
                if(!row.get("merchant").equals(c.merchant)||!row.get("cents").equals(c.cents)||
                     !row.get("scenario").equals(c.scenario.name()))throw new Conflict();
                return row;
            }
            if(used(c.key))throw new Conflict();
            int velocity=db.queryForObject("""
                SELECT count(*) FROM payments WHERE merchant=? AND created>statement_timestamp()-interval '1 minute'
                """,Integer.class,c.merchant);
            String rule=c.cents>500000?"AMOUNT":velocity>=5?"VELOCITY":null;
            db.update("INSERT INTO payments(id,merchant,cents,scenario,state,route,hold_rule) VALUES(?,?,?,?,?,?,?)",
                c.key,c.merchant,c.cents,c.scenario.name(),rule==null?"PENDING":"HELD",rule==null?"North":rule,rule);
            emit(c.key,rule==null?"PENDING":"HELD");
            return rule==null?route(c):find(c.key);
        });
    }
    Map<String,Object> review(UUID id, Review r){
        return tx.execute(s->{
            serialize();
            if(!exists("payments",id))throw new Conflict();
            var row=find(id);
            if(r.key.equals(row.get("review_key"))){
                // HELD is the initial state. Its only possible revision is zero.
                if(!r.decision.name().equals(row.get("decision"))||!r.reason.equals(row.get("reason"))
                        ||r.expectedVersion!=0L)throw new Conflict();
                return row;
            }
            if(!"HELD".equals(row.get("state"))||!r.expectedVersion.equals(row.get("version"))
                    ||used(r.key))throw new Conflict();
            boolean release=r.decision==Decision.RELEASE;
            String state=release?"PENDING":"REJECTED";
            db.update("""
                UPDATE payments SET version=version+1,state=?,route=?,review_key=?,decision=?,
                    reason=?,reviewed_at=clock_timestamp() WHERE id=?
                """,state,release?"North":row.get("route"),r.key,r.decision.name(),r.reason,id);
            if(release)emit(id,"RELEASED");
            emit(id,state);
            if(!release)return find(id);
            return route(new Charge(id,(String)row.get("merchant"),(long)row.get("cents"),
                    Scenario.valueOf((String)row.get("scenario"))));
        });
    }
    private Map<String,Object> route(Charge c){
        if(c.scenario==Scenario.DECLINE){
            db.update("UPDATE payments SET state='DECLINED',version=version+1 WHERE id=?",c.key);
            emit(c.key,"DECLINED");
            return find(c.key);
        }
        if(c.scenario==Scenario.TIMEOUT){
            // Simulator knows North never accepted the request. Retrying is safe here only.
            emit(c.key,"NORTH_TIMEOUT");
            db.update("UPDATE payments SET route='North > South' WHERE id=?",c.key);
        }
        db.update("INSERT INTO acquirer VALUES (?,?)",c.key,c.cents);
        if(c.scenario!=Scenario.UNCERTAIN)capture(c.key);
        if(c.scenario==Scenario.DUPLICATE)capture(c.key);
        return find(c.key);
    }
    private void capture(UUID id){
        var row=find(id);
        if(!row.get("state").equals("PENDING"))return;
        if(!exists("acquirer",id)||exists("ledger",id)||exists("bank",id))throw new Conflict();
        long amount=db.queryForObject("SELECT cents FROM acquirer WHERE op=?",Long.class,id);
        if(!row.get("cents").equals(amount))throw new Conflict();
        record(id,id,amount,"CAPTURED");
    }
    Map<String,Object> callback(UUID id){
        return tx.execute(s->{serialize();if(!exists("payments",id))throw new Conflict();capture(id);return find(id);});
    }
    Map<String,Object> refund(UUID id,Refund refund){
        return tx.execute(s->{
            serialize();
            if(exists("ledger",refund.key)){
                if(!db.queryForObject("SELECT payment=? AND cents=? FROM ledger WHERE op=?",Boolean.class,
                    id,-refund.cents,refund.key))throw new Conflict();
                return find(id);
            }
            if(used(refund.key)||db.update("""
                UPDATE payments SET refunded=refunded+? WHERE id=? AND state IN ('CAPTURED','PARTIAL')
                AND refunded+?<=cents AND (CAST(? AS bigint) IS NULL OR version=?)
                AND EXISTS(SELECT FROM ledger l JOIN acquirer a USING(op) JOIN bank b USING(op)
                    WHERE l.payment=payments.id AND l.op=payments.id AND l.cents=payments.cents
                        AND a.cents=l.cents AND b.cents=l.cents)
                """,refund.cents,id,refund.cents,refund.expectedVersion,refund.expectedVersion)!=1)throw new Conflict();
            var row=find(id);
            db.update("INSERT INTO acquirer VALUES (?,?)",refund.key,-refund.cents);
            record(refund.key,id,-refund.cents,row.get("refunded").equals(row.get("cents"))?"REFUNDED":"PARTIAL");
            return find(id);
        });
    }

    String export(String source){
        if(!Set.of("ledger","bank","acquirer").contains(source))throw new IllegalArgumentException();
        return "operation,cents\n"+String.join("",db.query("SELECT op,cents FROM "+source+" ORDER BY op",
               (r,n)->r.getString(1)+","+r.getLong(2)+"\n"));
    }
    private static final Pattern LINE=Pattern.compile("([0-9a-f-]{36}),(-?[1-9][0-9]{0,8})");
    private static Map<UUID,List<Long>> parse(String csv){
        if(csv==null||csv.length()>8_000_000)throw new IllegalArgumentException();
        var lines=csv.lines().iterator();
        if(!lines.hasNext()||!lines.next().equals("operation,cents"))throw new IllegalArgumentException();
        var out=new HashMap<UUID,List<Long>>();
        var matcher=LINE.matcher("");
        while(lines.hasNext()){
            String line=lines.next();
            if(!matcher.reset(line).matches())throw new IllegalArgumentException();
            String key=matcher.group(1);
            var id=UUID.fromString(key);
            if(!id.toString().equals(key))throw new IllegalArgumentException();
            out.computeIfAbsent(id,k->new ArrayList<>()).add(Long.parseLong(line,37,line.length(),10));
        }
        return out;
    }
    record Difference(UUID operation,List<Long> ledger,List<Long> acquirer,List<Long> bank){}
    record Settlement(int operations,int matched,long ledgerNet,long bankNet,long acquirerNet,
                      List<Difference> differences){}
    private static long sum(Map<UUID,List<Long>> amounts){
        long n=0;
        for(var values:amounts.values())for(long value:values)n=Math.addExact(n,value);
        return n;
    }
    List<Difference> reconcile(String processor,String statement){
        return settlement(processor,statement).differences();
    }
    Settlement settlement(String processor,String statement){
        var a=parse(processor);
        var b=parse(statement);
        var ledger=new HashMap<UUID,List<Long>>();
        db.query("SELECT op,cents FROM ledger ORDER BY op",r->{
            ledger.put(r.getObject(1,UUID.class),List.of(r.getLong(2)));
        });
        var ids=new HashSet<>(ledger.keySet());
        ids.addAll(a.keySet());
        ids.addAll(b.keySet());
        var differences=ids.stream().filter(id->!ledger.containsKey(id)||!ledger.get(id).equals(a.get(id))||
            !ledger.get(id).equals(b.get(id))).sorted()
            .map(id->new Difference(id,ledger.get(id),a.get(id),b.get(id))).toList();
        return new Settlement(ids.size(),ids.size()-differences.size(),sum(ledger),sum(b),sum(a),differences);
    }

    private static final Set<String> STATES=Set.of("","PENDING","HELD","REJECTED","DECLINED","CAPTURED","PARTIAL","REFUNDED");
    Map<String,Object> snapshot(String status,int offset,int limit,String state,String q){
        if(offset<0||limit<1||limit>100||!STATES.contains(state)||q.length()>64||q.indexOf(0)>=0)
            throw new IllegalArgumentException();
        return reads.execute(tx->{
            var summary=new LinkedHashMap<>(db.queryForMap("""
                SELECT count(*) AS count, count(*) FILTER(WHERE state='HELD') AS held,
                  coalesce(sum(cents) FILTER(WHERE state='HELD'),0) AS "heldCents",
                  count(*) FILTER(WHERE state='PENDING') AS pending,
                  coalesce(sum(cents) FILTER(WHERE state='PENDING'),0) AS "pendingCents",
                  coalesce(sum(cents) FILTER(WHERE state IN ('CAPTURED','PARTIAL','REFUNDED')),0) AS "capturedCents",
                  coalesce(sum(refunded),0) AS "refundedCents",
                  count(*) FILTER(WHERE decision='RELEASE') AS released,
                  count(*) FILTER(WHERE decision='REJECT') AS rejected
                FROM payments
                """));
            summary.putAll(db.queryForMap("""
                SELECT count(*) AS operations,coalesce(sum(l.cents),0) AS "ledgerNet",
                    coalesce(sum(b.cents),0) AS "bankNet",coalesce(sum(a.cents),0) AS "acquirerNet",
                    count(*) FILTER(WHERE l.cents IS DISTINCT FROM a.cents
                        OR l.cents IS DISTINCT FROM b.cents) AS mismatches
                FROM ledger l FULL JOIN acquirer a USING(op) FULL JOIN bank b USING(op)
                """));
            summary.put("reconciled",summary.get("mismatches").equals(0L));
            String where=" FROM payments WHERE (?='' OR state=?) AND (?='' OR strpos(id::text,?)>0 OR strpos(merchant,?)>0)";
            String term=q.strip().toLowerCase(Locale.ROOT);
            long total=db.queryForObject("SELECT count(*)"+where,Long.class,state,state,term,term,term);
            var items=db.queryForList("SELECT *"+where+" ORDER BY created DESC,id LIMIT ? OFFSET ?",
                    state,state,term,term,term,limit,offset);
            return Map.<String,Object>of("items",items,"total",total,"limit",limit,"offset",offset,
                    "status",status,"summary",summary,"net",summary.get("ledgerNet"),
                    "pending",db.queryForObject("SELECT count(*) FROM outbox WHERE sent=false",Long.class));
        });
    }
}
