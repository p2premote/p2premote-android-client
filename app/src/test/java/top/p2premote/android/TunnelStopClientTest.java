package top.p2premote.android;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;
import org.junit.Test;
import static org.junit.Assert.*;

public final class TunnelStopClientTest {
    private JSONObject read(DataInputStream input) throws Exception {
        return new JSONObject(new String(HealthFrameCodec.read(input), StandardCharsets.UTF_8));
    }

    @Test public void waitsForPeerClosureBeforeReturning() throws Exception {
        ExecutorService workers = Executors.newFixedThreadPool(2);
        CountDownLatch received = new CountDownLatch(1);
        CountDownLatch close = new CountDownLatch(1);
        try (ServerSocket listener = new ServerSocket(0)) {
            Future<?> server = workers.submit(() -> {
                try (Socket socket = listener.accept()) {
                    socket.setSoTimeout(3000);
                    DataInputStream input = new DataInputStream(socket.getInputStream());
                    DataOutputStream output = new DataOutputStream(socket.getOutputStream());
                    JSONObject hello = read(input).getJSONObject("c");
                    assertEquals(77, hello.getLong("source_device_id"));
                    assertEquals(3, hello.getInt("protocol_version"));
                    HealthFrameCodec.write(output, "{\"t\":\"HelloAck\",\"c\":{\"ok\":true,\"protocol_version\":4}}");
                    JSONObject stop = read(input);
                    assertEquals("Stop", stop.getString("t"));
                    assertEquals("remote_manual_disconnect", stop.getJSONObject("c").getString("reason"));
                    assertEquals(-1, input.read());
                    received.countDown();
                    assertTrue(close.await(2, TimeUnit.SECONDS));
                } catch (Exception error) { throw new RuntimeException(error); }
            });
            Future<?> client = workers.submit(() -> {
                try { TunnelStopClient.stop(77, "127.0.0.1", listener.getLocalPort()); }
                catch (Exception error) { throw new RuntimeException(error); }
            });
            assertTrue(received.await(3, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> client.get(100, TimeUnit.MILLISECONDS));
            close.countDown();
            client.get(3, TimeUnit.SECONDS);
            server.get(3, TimeUnit.SECONDS);
        } finally {
            close.countDown();
            workers.shutdownNow();
        }
    }

    @Test public void rejectsFailedHandshake() throws Exception {
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try (ServerSocket listener = new ServerSocket(0)) {
            Future<?> server = workers.submit(() -> {
                try (Socket socket = listener.accept()) {
                    read(new DataInputStream(socket.getInputStream()));
                    HealthFrameCodec.write(new DataOutputStream(socket.getOutputStream()),
                            "{\"t\":\"HelloAck\",\"c\":{\"ok\":false,\"protocol_version\":4}}");
                } catch (Exception error) { throw new RuntimeException(error); }
            });
            assertThrows(IOException.class,
                    () -> TunnelStopClient.stop(77, "127.0.0.1", listener.getLocalPort()));
            server.get(3, TimeUnit.SECONDS);
        } finally { workers.shutdownNow(); }
    }
}
