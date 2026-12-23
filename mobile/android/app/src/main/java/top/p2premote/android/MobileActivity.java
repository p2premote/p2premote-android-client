package top.p2premote.android;

import android.Manifest;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import io.flutter.embedding.android.FlutterActivity;
import io.flutter.embedding.engine.FlutterEngine;
import io.flutter.plugin.common.EventChannel;
import io.flutter.plugin.common.MethodChannel;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public final class MobileActivity extends FlutterActivity {
    private static final int VPN_REQUEST = 410, NOTIFICATION_REQUEST = 411;
    private static final String DEFAULT_SERVER = "https://cli.p2premote.top";
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private SessionStore store;
    private ApiClient api;
    private JSONObject tunnel = new JSONObject(), speed = new JSONObject();
    private String presence = PresenceService.STATE_DISCONNECTED;
    private MethodChannel.Result pendingVpn, pendingNotification;
    private Intent pendingTunnel;
    private EventChannel.EventSink events;
    private boolean closed;

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            try {
                JSONObject snapshot = new JSONObject();
                Bundle extras = intent.getExtras();
                if (extras != null) for (String key : extras.keySet()) snapshot.put(key, extras.get(key));
                String kind;
                if (WsConnection.ACTION_SESSION_REVOKED.equals(intent.getAction())) {
                    kind = "session_revoked";
                } else if (WgvpnService.ACTION_SPEED_RESULT.equals(intent.getAction())) {
                    speed = snapshot; kind = "speed_test";
                } else if (PresenceService.ACTION_STATUS.equals(intent.getAction())) {
                    presence = intent.getStringExtra(PresenceService.EXTRA_STATE); kind = "presence";
                } else {
                    tunnel = snapshot; kind = "tunnel";
                }
                emit(kind, snapshot);
            } catch (Exception error) { android.util.Log.e("MobileActivity", "Cannot read service state", error); }
        }
    };

    @Override public void onCreate(Bundle state) {
        store = new SessionStore(this);
        api = new ApiClient(store);
        DeviceIdentity.init(getApplicationContext());
        super.onCreate(state);
        IntentFilter filter = new IntentFilter(WgvpnService.ACTION_STATUS);
        filter.addAction(WgvpnService.ACTION_SPEED_RESULT);
        filter.addAction(PresenceService.ACTION_STATUS);
        filter.addAction(WsConnection.ACTION_SESSION_REVOKED);
        ContextCompat.registerReceiver(this, receiver, filter, InternalBroadcasts.PERMISSION,
                null, ContextCompat.RECEIVER_NOT_EXPORTED);
        startService(new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_QUERY));
    }

    @Override public void configureFlutterEngine(FlutterEngine engine) {
        super.configureFlutterEngine(engine);
        new EventChannel(engine.getDartExecutor().getBinaryMessenger(), "top.p2premote/mobile-events")
                .setStreamHandler(new EventChannel.StreamHandler() {
                    @Override public void onListen(Object arguments, EventChannel.EventSink sink) {
                        events = sink;
                        emit("tunnel", tunnel);
                        emit("speed_test", speed);
                    }
                    @Override public void onCancel(Object arguments) { events = null; }
                });
        new MethodChannel(engine.getDartExecutor().getBinaryMessenger(), "top.p2premote/mobile")
                .setMethodCallHandler((call, result) -> {
                    if (!"command".equals(call.method)) { result.notImplemented(); return; }
                    try {
                        JSONObject request = new JSONObject((String) call.arguments);
                        String type = request.getString("t");
                        JSONObject data = request.optJSONObject("c");
                        switch (type) {
                            case "StartActiveTunnelJob": connect(data, result); return;
                            case "ShareDiagLog": shareLog(); reply(result, null); return;
                            case "OpenDownloadPage": {
                                String rawUrl = data == null ? "" : data.optString("url", "").trim();
                                String targetUrl = (rawUrl.startsWith("http://") || rawUrl.startsWith("https://"))
                                        ? rawUrl
                                        : "https://www.p2premote.top/#download";
                                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(targetUrl)));
                                reply(result, null); return;
                            }
                            case "OpenNotificationSettings":
                                startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:" + getPackageName())));
                                reply(result, null); return;
                            case "ResumeSession":
                                ContextCompat.startForegroundService(this, new Intent(this, PresenceService.class).setAction(PresenceService.ACTION_START));
                                requestNotifications(result); return;
                            case "Status": reply(result, status()); return;
                            case "DisconnectActiveTunnel":
                                startService(new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_STOP));
                                tunnel.put("state", "stopping").put("message", "正在断开连接");
                                emit("tunnel", tunnel);
                                reply(result, null); return;
                            case "TestTunnelSpeed":
                                startService(new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_TEST_SPEED));
                                reply(result, null); return;
                            default:
                                executor.execute(() -> {
                                    try {
                                        Object value = execute(type, data == null ? new JSONObject() : data);
                                        runOnUiThread(() -> { if (!closed) reply(result, value); });
                                    } catch (Exception error) {
                                        runOnUiThread(() -> { if (!closed) fail(result, error); });
                                    }
                                });
                        }
                    } catch (Exception error) { fail(result, error); }
                });
    }

    private JSONObject status() throws Exception {
        Session session = store.load();
        JSONObject value = new JSONObject().put("logged_in", session != null)
                .put("client_version", BuildConfig.VERSION_NAME).put("mobile_tunnel", tunnel)
                .put("notification_granted", Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
                .put("presence", presence).put("selected_device_id", store.getSelectedDeviceId());
        if (session != null) value.put("device_id", session.deviceId).put("device_uuid", session.deviceUuid)
                .put("username", session.username).put("member_level", session.memberLevel)
                .put("member_expire_time", session.memberExpireTime).put("trial_expire_time", session.trialExpireTime)
                .put("trial_remaining_days", session.trialRemainingDays).put("is_pro", session.isPro);
        return value;
    }

    private Object execute(String type, JSONObject data) throws Exception {
        Session session = store.load();
        String server = data.optString("server_url", session == null ? DEFAULT_SERVER : session.serverUrl);
        switch (type) {
            case "CheckVersion": {
                ClientVersionPolicy p = api.getClientVersionPolicy(server);
                boolean force = p.requiresForceUpdate(BuildConfig.VERSION_NAME);
                if (force) {
                    startService(new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_STOP));
                    startService(new Intent(this, PresenceService.class).setAction(PresenceService.ACTION_STOP));
                }
                return new JSONObject().put("latest_version", p.latestVersion).put("min_supported_version", p.minSupportedVersion)
                        .put("download_url", p.downloadUrl)
                        .put("release_notes", p.releaseNotes).put("force_update", force).put("has_update", p.hasUpdate(BuildConfig.VERSION_NAME));
            }
            case "Login":
                ClientVersionPolicy policy = api.getClientVersionPolicy(server);
                if (policy.requiresForceUpdate(BuildConfig.VERSION_NAME)) throw new IllegalStateException("当前版本需要更新，请前往官网下载新版本");
                api.login(server, data.getString("identifier"), data.getString("password"));
                api.registerCurrentDevice(this);
                return null;
            case "GetLoginSessions": return api.loginSessions();
            case "RevokeLoginSession": api.revokeSession(data.getString("id")); return null;
            case "GetDeviceList": {
                JSONArray list = new JSONArray();
                for (DeviceItem d : api.listDevices()) list.put(new JSONObject()
                        .put("device_id", d.id).put("device_uuid", d.uuid).put("device_name", d.name)
                        .put("device_alias", d.alias).put("device_type", d.type).put("status", d.status)
                        .put("system_version", d.systemVersion).put("client_version", d.clientVersion)
                        .put("lan_ip", d.lanIp).put("public_ip", d.publicIp).put("wake_available", d.wakeAvailable)
                        .put("remote_access", new JSONObject().put("protocol", d.remoteAccessProtocol)
                                .put("enabled", d.remoteAccessEnabled).put("port", d.remoteAccessPort)));
                return list;
            }
            case "WakeDevice": return api.wakeDevice(data.getLong("device_id"));
            case "SelectDevice": store.setSelectedDeviceId(data.getLong("device_id")); return null;
            case "UpdateDeviceAlias": api.updateDeviceAlias(data.getLong("device_id"), data.getString("alias")); return null;
            case "SendVerificationCode": api.sendVerificationCode(server, data.getString("email"), data.getString("purpose")); return null;
            case "RegisterByEmailCode": api.registerByEmail(server, data.getString("username"), data.getString("email"),
                    data.getString("password"), data.getString("verification_code"), data.optString("invite_code")); return null;
            case "ResetPasswordByEmailCode": api.resetPassword(server, data.getString("email"), data.getString("verification_code"), data.getString("new_password")); return null;
            case "GetConnectionPreferences": {
                ConnectionPreferences p = ConnectionPreferences.load(this);
                return new JSONObject().put("prefer_ipv6", p.ipv6).put("prefer_tcp", p.tcp);
            }
            case "SaveConnectionPreferences":
                if (!new ConnectionPreferences(data.getBoolean("prefer_ipv6"), data.getBoolean("prefer_tcp")).save(this)) throw new IllegalStateException("连接设置保存失败");
                return null;
            case "ClearDiagLog": DiagLog.clear(this); return null;
            case "Logout":
                startService(new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_STOP));
                startService(new Intent(this, PresenceService.class).setAction(PresenceService.ACTION_STOP));
                try {
                    api.revokeCurrent();
                } catch (Exception e) {
                    android.util.Log.w("MobileActivity", "Could not confirm server logout");
                }
                store.clear();
                return null;
            default: throw new IllegalArgumentException("未知手机端操作：" + type);
        }
    }

    private void connect(JSONObject data, MethodChannel.Result result) throws Exception {
        if (pendingVpn != null) throw new IllegalStateException("正在等待 VPN 授权");
        store.setSelectedDeviceId(data.getLong("peer_device_id"));
        Intent intent = new Intent(this, WgvpnService.class).setAction(WgvpnService.ACTION_START)
                .putExtra(WgvpnService.EXTRA_DEVICE_ID, data.getLong("peer_device_id"))
                .putExtra(WgvpnService.EXTRA_DEVICE_UUID, data.getString("peer_device_uuid"))
                .putExtra(WgvpnService.EXTRA_DEVICE_NAME, data.optString("peer_device_name"));
        Intent permission = VpnService.prepare(this);
        if (permission == null) { ContextCompat.startForegroundService(this, intent); reply(result, null); }
        else { pendingVpn = result; pendingTunnel = intent; startActivityForResult(permission, VPN_REQUEST); }
    }
    private void requestNotifications(MethodChannel.Result result) {
        if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) { reply(result, true); return; }
        if (pendingNotification != null) { result.error("PERMISSION_PENDING", "正在等待通知授权", null); return; }
        pendingNotification = result;
        requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, NOTIFICATION_REQUEST);
    }
    @Override protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != VPN_REQUEST || pendingVpn == null) return;
        MethodChannel.Result result = pendingVpn;
        Intent intent = pendingTunnel;
        pendingVpn = null; pendingTunnel = null;
        if (resultCode != Activity.RESULT_OK) { result.error("VPN_DENIED", "VPN 授权已取消", null); return; }
        try { ContextCompat.startForegroundService(this, intent); reply(result, null); }
        catch (Exception error) { fail(result, error); }
    }
    @Override public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(requestCode, permissions, results);
        if (requestCode == NOTIFICATION_REQUEST && pendingNotification != null) {
            reply(pendingNotification, results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED);
            pendingNotification = null;
        }
    }
    private void shareLog() {
        File file = DiagLog.file(this);
        if (file == null || !file.isFile()) throw new IllegalStateException("暂无诊断日志");
        Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".diagfileprovider", file);
        Intent send = new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(send, "分享诊断日志"));
    }
    private void emit(String kind, JSONObject data) {
        if (events == null) return;
        try { events.success(new JSONObject().put("kind", kind).put("data", data).toString()); }
        catch (Exception error) { events.error("EVENT_FAILED", error.getMessage(), null); }
    }
    private static void reply(MethodChannel.Result result, Object value) {
        try { result.success(new JSONObject().put("t", "CommandResponse").put("c",
                new JSONObject().put("ok", true).put("data", value == null ? JSONObject.NULL : value)).toString()); }
        catch (Exception error) { fail(result, error); }
    }
    private static void fail(MethodChannel.Result result, Exception error) { result.error("COMMAND_FAILED", error.getMessage(), null); }
    @Override protected void onDestroy() {
        closed = true; events = null;
        unregisterReceiver(receiver);
        if (pendingVpn != null) pendingVpn.error("ACTIVITY_CLOSED", "VPN 授权窗口已关闭", null);
        if (pendingNotification != null) pendingNotification.error("ACTIVITY_CLOSED", "通知授权窗口已关闭", null);
        executor.shutdown();
        super.onDestroy();
    }
}
