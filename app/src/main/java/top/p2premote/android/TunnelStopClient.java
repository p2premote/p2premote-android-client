package top.p2premote.android;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

final class TunnelStopClient {
    static void stop(long sourceDeviceId, String host, int port) throws Exception {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), 3000);
            socket.setSoTimeout(3000);
            DataInputStream in = new DataInputStream(socket.getInputStream());
            DataOutputStream out = new DataOutputStream(socket.getOutputStream());
            HealthFrameCodec.write(out, new JSONObject().put("t", "Hello")
                    .put("c", new JSONObject().put("source_device_id", sourceDeviceId)
                            .put("protocol_version", 3)).toString());
            JSONObject ack = new JSONObject(new String(HealthFrameCodec.read(in), StandardCharsets.UTF_8));
            JSONObject content = ack.optJSONObject("c");
            if (!"HelloAck".equals(ack.optString("t")) || content == null
                    || !content.optBoolean("ok") || (content.optInt("protocol_version") > 0 && content.optInt("protocol_version") < 3)) {
                throw new IOException("Tunnel stop handshake rejected");
            }
            HealthFrameCodec.write(out, "{\"t\":\"Stop\",\"c\":{\"reason\":\"remote_manual_disconnect\"}}");
            socket.shutdownOutput();
            if (in.read() != -1) throw new IOException("Unexpected tunnel stop response");
        }
    }
}
