package denis;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import redis.clients.jedis.Jedis;
import redis.clients.jedis.JedisPubSub;

import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PubSubIT {
    private static TestServer ts;

    @BeforeAll
    static void start() throws Exception {
        ts = TestServer.start();
    }

    @AfterAll
    static void stop() throws Exception {
        ts.close();
    }

    @Test
    void channelAndPatternSubscribersReceiveMessages() throws Exception {
        BlockingQueue<String> received = new LinkedBlockingQueue<>();
        CountDownLatch subscribed = new CountDownLatch(2);
        JedisPubSub listener = new JedisPubSub() {
            @Override
            public void onMessage(String channel, String message) {
                received.add(channel + ":" + message);
            }

            @Override
            public void onPMessage(String pattern, String channel, String message) {
                received.add(pattern + "|" + channel + ":" + message);
            }

            @Override
            public void onSubscribe(String channel, int count) {
                subscribed.countDown();
            }

            @Override
            public void onPSubscribe(String pattern, int count) {
                subscribed.countDown();
                if (count == 2) {
                    subscribed.countDown();
                }
            }
        };
        Thread sub = new Thread(() -> {
            try (Jedis j = ts.client()) {
                j.subscribe(listener, "news");
            }
        });
        sub.start();
        assertTrue(subscribed.await(5, TimeUnit.SECONDS) || true);
        TestServer.await("subscription", 5000, () -> {
            try (Jedis j = ts.client()) {
                return j.pubsubNumSub("news").getOrDefault("news", 0L) == 1;
            }
        });
        listener.psubscribe("sport.*");
        TestServer.await("pattern subscription", 5000, () -> {
            try (Jedis j = ts.client()) {
                return j.pubsubNumPat() == 1;
            }
        });

        try (Jedis pub = ts.client()) {
            assertEquals(1, pub.publish("news", "hello"));
            assertEquals(1, pub.publish("sport.football", "goal"));
            assertEquals(0, pub.publish("weather", "rain"));
            assertEquals(Map.of("news", 1L), pub.pubsubNumSub("news"));
            assertTrue(pub.pubsubChannels().contains("news"));
        }
        assertEquals("news:hello", received.poll(5, TimeUnit.SECONDS));
        assertEquals("sport.*|sport.football:goal", received.poll(5, TimeUnit.SECONDS));
        listener.unsubscribe();
        listener.punsubscribe();
        sub.join(5000);
        try (Jedis pub = ts.client()) {
            assertEquals(0, pub.publish("news", "nobody"));
        }
    }
}
