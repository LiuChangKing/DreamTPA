package com.liuchangking.dreamtpa;

import com.liuchangking.dreamengine.config.Config;
import com.liuchangking.dreamengine.service.RedisManager;
import com.liuchangking.dreamtpa.request.RequestBinding;
import com.liuchangking.dreamtpa.transport.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import redis.clients.jedis.Jedis;
import java.util.UUID;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="DREAMENGINE_TEST_REDIS_PORT", matches="[0-9]+")
class TransportRedisTest {
    @Test void wireDeliversVersionedRequestsAndRejectsLegacyAndExpiredPayloads() throws Exception {
        Config.redisEnabled=true;Config.redisHost="127.0.0.1";Config.redisPass=null;Config.redisDb=0;
        Config.redisPort=Integer.parseInt(System.getenv("DREAMENGINE_TEST_REDIS_PORT"));RedisManager.getInstance();
        BlockingQueue<TpaPacket> received=new LinkedBlockingQueue<>();CountDownLatch connected=new CountDownLatch(1);
        try(TpaTransport transport=new TpaTransport(received::add, ready->{if(ready)connected.countDown();});Jedis jedis=RedisManager.getPool().getResource()) {
            transport.start();assertTrue(connected.await(5,TimeUnit.SECONDS));
            long now=System.currentTimeMillis();var b=new RequestBinding(UUID.randomUUID(),UUID.randomUUID(),"甲",UUID.randomUUID(),"乙","a","b",UUID.randomUUID(),UUID.randomUUID(),now,now+10000);
            var packet=new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",b);
            assertTrue(transport.publish(packet).get(5,TimeUnit.SECONDS));assertEquals(packet,received.poll(5,TimeUnit.SECONDS));
            jedis.publish("dream:tpa","COMMAND|TpAccept|old");jedis.publish("dream:tpa:v2","COMMAND|TpAccept|old");
            jedis.publish("dream:tpa:v2","{}");
            var expired=new RequestBinding(UUID.randomUUID(),b.requester(),"甲",b.target(),"乙","a","b",b.sourceSession(),b.targetSession(),now-20000,now-10000);
            jedis.publish("dream:tpa:v2",new com.google.gson.Gson().toJson(new TpaPacket(2,TpaPacket.Kind.REQUEST,"a",expired)));
            assertNull(received.poll(200,TimeUnit.MILLISECONDS));
        }
    }
}
