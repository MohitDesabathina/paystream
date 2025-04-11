package pay;

import org.springframework.kafka.test.EmbeddedKafkaKraftBroker;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.StringSerializer;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.Future;

final class Bus implements AutoCloseable {
    static final String TOPIC="payment-events";
    final EmbeddedKafkaKraftBroker broker=new EmbeddedKafkaKraftBroker(1,1,TOPIC);
    final KafkaProducer<String,String> producer;
    Bus(){
        broker.brokerProperty("auto.create.topics.enable","false");
        broker.afterPropertiesSet();
        try{
            producer=new KafkaProducer<>(Map.of("bootstrap.servers",broker.getBrokersAsString(),
                "acks","all","max.block.ms",5000,"enable.idempotence",true),
                new StringSerializer(),new StringSerializer());
        }catch(RuntimeException e){broker.destroy();throw e;}
    }

    record Message(long seq, UUID event, UUID payment, String state) {
        ProducerRecord<String,String> wire(){
            return new ProducerRecord<>(TOPIC,0,payment.toString(),event+" "+state);
        }
    }

    static List<Message> pending(Payments p){
        return p.db.query("SELECT seq,event,payment,state FROM outbox WHERE NOT sent ORDER BY seq LIMIT 100",
                (r,n)->new Message(r.getLong(1), r.getObject(2,UUID.class),r.getObject(3,UUID.class),r.getString(4)));
    }

    static int acknowledge(Payments p,List<Message> batch){
        if(batch.isEmpty())return 0;
        if(batch.size()>100)throw new IllegalArgumentException("Outbox batch exceeds limit");
        // Match each immutable payload, not a range of sequences. An insert can
        // become visible between publish and acknowledgement and must not be lost.
        String tuples=String.join(",",Collections.nCopies(batch.size(),"(?,?,?,?)"));
        return p.tx.execute(status->{
            int updated=p.db.update("""
                UPDATE outbox o SET sent=true
                FROM (VALUES %s) AS v(seq,event,payment,state)
                WHERE NOT o.sent AND (o.seq,o.event,o.payment,o.state)=(v.seq,v.event,v.payment,v.state)
                """.formatted(tuples),statement->{
                    int i=1;
                    for(var row:batch){
                        statement.setLong(i++,row.seq());
                        statement.setObject(i++,row.event());
                        statement.setObject(i++,row.payment());
                        statement.setString(i++,row.state());
                    }
                });
            if(updated!=batch.size())throw new IllegalStateException("Outbox changed during publish");
            return updated;
        });
    }

    synchronized int flush(Payments p)throws Exception{
        var batch=pending(p);
        if(batch.isEmpty())return 0;
        var sends=new ArrayList<Future<RecordMetadata>>(batch.size());
        long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(10);
        for(var row:batch){
            if(System.nanoTime()-deadline>=0)throw new TimeoutException("Kafka publish timeout");
            sends.add(producer.send(row.wire()));
        }
        long previous=-1;
        for(var send:sends){
            var ack=send.get(deadline-System.nanoTime(),TimeUnit.NANOSECONDS);
            if(!TOPIC.equals(ack.topic()) || ack.partition()!=0 || ack.offset()<=previous)
                throw new IllegalStateException("Unexpected Kafka acknowledgement");
            previous=ack.offset();
        }
        // Never hold payment locks across broker IO. A lost acknowledgement
        // retries with the original event UUID; consumers must deduplicate it.
        return acknowledge(p,batch);
    }

    public synchronized void close(){try{producer.close();}finally{broker.destroy();}}
}
