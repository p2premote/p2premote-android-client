package top.p2premote.android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import libwgmobile.Keypair;
import libwgmobile.Libwgmobile;
import libwgmobile.WgResult;
import libwgmobile.WgTransferStats;
import top.p2premote.android.PunchNative.ExchangeResult;
import top.p2premote.android.PunchNative.TunnelResult;

/**
 * wgvpn 隧道服务（Foreground + VpnService）。
 *
 * 实现完整的 wgvpn active 建链/断链流程，对齐桌面端新 P2P 信令协议（commit 346a5e2）：
 *   - 生成/加载 WG 密钥对
 *   - POST /api/v1/p2p/open -> connection_id + access_grant（无 punch_token）
 *   - 客户端生成 punch_token + attempt_id
 *   - WS p2p_notify(attempt_start) -> 服务端 ack
 *   - WS 等待被动端 attempt_ready（≤30s）
 *   - gonc Exchange(punch_token) -> 双方虚拟 IP + 公钥
 *   - gonc StartUdpTunnel -> local_forward_port
 *   - VpnService establish TUN fd + WG Start/AddPeer + 等握手
 *   - POST /api/v1/p2p/end {connection_id}
 *   - 广播状态到 UI
 *
 * WS 信令通过 WsConnection 单例收发（与 PresenceService 共享同一连接）。
 *
 * TUN fd 所有权契约（对齐 libwgmobile WgStartWithBorrowedTunFd 的 fd 复制
 * 实现，评审 C3 + round 2）：Java 侧把原 fd 生命周期收敛在建链流程的局部
 * PFD 上，TunFdHandoff 保证 wgStart 调用结束后（无论成功、失败还是抛异常）
 * 恰一次关闭；Go 侧在 WgStartWithBorrowedTunFd 内部复制该 fd，并独占副本
 * 的全部路径关闭责任（内部失败立即关副本，成功时 WgStop 关副本）。
 * 双方各自只关闭自己拥有的 fd，杜绝 double-close 与泄漏。
 */
public final class WgvpnService extends VpnService {
    private final DiscoveryMulticastLease upnpDiscovery = new DiscoveryMulticastLease(
            new DiscoveryMulticastLease.Backend() {
                private android.net.wifi.WifiManager.MulticastLock lock;
                @Override public boolean acquire() {
                    try {
                        ConnectivityManager manager = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
                        Network network = currentUnderlyingNetwork();
                        if (network == null && manager != null) network = manager.getActiveNetwork();
                        NetworkCapabilities caps = manager == null || network == null ? null : manager.getNetworkCapabilities(network);
                        if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
                                || caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return false;
                        android.net.wifi.WifiManager wifi = (android.net.wifi.WifiManager)
                                getApplicationContext().getSystemService(WIFI_SERVICE);
                        if (wifi == null) return false;
                        if (lock == null) { lock = wifi.createMulticastLock("p2premote-upnp-discovery"); lock.setReferenceCounted(false); }
                        lock.acquire();
                        return true;
                    } catch (RuntimeException e) { Log.w(TAG, "UPnP multicast unavailable", e); return false; }
                }
                @Override public void release() {
                    try { if (lock != null && lock.isHeld()) lock.release(); }
                    catch (RuntimeException e) { Log.w(TAG, "UPnP multicast release failed", e); }
                }
            });

    private static final String TAG = "WgvpnService";

    static final String ACTION_START = "top.p2premote.android.action.WGVPN_START";
    static final String ACTION_STOP = "top.p2premote.android.action.WGVPN_STOP";
    static final String ACTION_STATUS = "top.p2premote.android.action.WGVPN_STATUS";
    static final String ACTION_TEST_SPEED = "top.p2premote.android.action.WGVPN_TEST_SPEED";
    static final String ACTION_SPEED_RESULT = "top.p2premote.android.action.WGVPN_SPEED_RESULT";
    /** Activity 重建后查询当前隧道状态，服务收到后回发一次 ACTION_STATUS 广播。 */
    static final String ACTION_QUERY = "top.p2premote.android.action.WGVPN_QUERY";

    static final String EXTRA_DEVICE_ID = "device_id";
    static final String EXTRA_DEVICE_UUID = "device_uuid";
    static final String EXTRA_DEVICE_NAME = "device_name";
    static final String EXTRA_STATE = "state";
    static final String EXTRA_MESSAGE = "message";
    static final String EXTRA_TCP_RETRY = "tcp_retry_recommended";
    static final String EXTRA_SYMMETRIC_NAT_HELP = "symmetric_nat_help_recommended";
    static final String EXTRA_NETWORK = "network";
    static final String EXTRA_VIRTUAL_IP = "virtual_ip";
    static final String EXTRA_PEER_VIRTUAL_IP = "peer_virtual_ip";
    static final String EXTRA_EXPOSED_LAN = "exposed_lan";
    /** 隧道连接时间（ms 时间戳），CONNECTED 时带出，断开时为 0。 */
    static final String EXTRA_CONNECTED_AT = "connected_at";
    /** 累计下载字节数（从对端接收），CONNECTED 时实时更新。 */
    static final String EXTRA_RX_BYTES = "rx_bytes";
    /** 累计上传字节数（发送到对端），CONNECTED 时实时更新。 */
    static final String EXTRA_TX_BYTES = "tx_bytes";
    static final String EXTRA_LATENCY_MS = "latency_ms";
    static final String EXTRA_SPEED_SUCCESS = "speed_success";
    static final String EXTRA_SPEED_LATENCY_MS = "speed_latency_ms";
    static final String EXTRA_SPEED_DOWNLOAD_MBPS = "speed_download_mbps";
    static final String EXTRA_SPEED_UPLOAD_MBPS = "speed_upload_mbps";

    private static final String CHANNEL_ID = "p2premote_wgvpn";
    private static final int NOTIFICATION_ID = 2001;

    // wgvpn 常量（对齐桌面 p2p.rs wgvpn_flow）
    private static final String WGVPN_CIDR_PREFIX = "100.99.71.";
    private static final int WGVPN_MTU = 1280;
    private static final int WG_LISTEN_PORT = 51820;
    /** WireGuard 握手超时（秒），对齐桌面端 core/src/p2p/wgvpn_flow.rs::WIREGUARD_HANDSHAKE_TIMEOUT。 */
    private static final int WG_HANDSHAKE_TIMEOUT_SEC = 30;
    /** 建链前等待 WS 信令通道就绪超时（毫秒），对齐桌面端 ws.rs::wait_for_tunnel_signal。 */
    private static final long WS_SIGNAL_READY_TIMEOUT_MS = 15_000L;
    private static final int EXCHANGE_TIMEOUT_SEC = 60;
    /** gonc UDP 打洞总超时。对齐桌面端（gonc 已支持循环重试到超时），45s 偏小会限制重试次数。 */
    private static final int UDP_TUNNEL_TIMEOUT_SEC = 100;
    private static final int IP_RANGE_START_OFFSET = 2;   // 100.99.71.2
    private static final int IP_RANGE_END_OFFSET = 254;   // 100.99.71.254
    private static final int PERSISTENT_KEEPALIVE = 25;
    /** 等待被动端 attempt_ready 的超时（对齐桌面 30s）。 */
    private static final int PEER_READY_TIMEOUT_SEC = 30;
    /** CONNECTED 后流量统计轮询间隔。WG rekey 会清零计数器，轮询需检测 wrap。 */
    private static final long TRAFFIC_POLL_INTERVAL_MS = 2000L;
    /**
     * 隧道控制协议版本。报 v3（本端消息集的基线版本）：v3→v5 仅 Hello
     * 的 session_secret 增删，本端从未携带该字段，消息结构与 v5 互通。
     * 兼容策略：不设版本上限，只要求对端不低于最低兼容版本 —— 版本号
     * 升级但消息实际兼容时不应被拒；将来出现破坏性变更时提高下限即可。
     */
    private static final int TUNNEL_CONTROL_PROTOCOL_VERSION = 3;
    /** 最低可互连的协议版本，低于此值说明对端过旧，需升级后重试。 */
    private static final int TUNNEL_CONTROL_PROTOCOL_MIN_COMPAT = 3;
    /** 健康连接 / 心跳各项超时（秒），对齐桌面 p2p.rs active_health_session。 */
    private static final int HEALTH_CONNECT_TIMEOUT_SEC = 10;
    private static final int HEALTH_HANDSHAKE_TIMEOUT_SEC = 5;
    private static final int HEALTH_PING_INTERVAL_SEC = 5;
    private static final int HEALTH_PONG_TIMEOUT_SEC = 5;
    private static final int HEALTH_RECONNECT_DELAY_SEC = 5;
    /** 连续 60 秒未收到健康通道成功响应，连接已不可信，不能继续显示为 CONNECTED。 */
    private static final long HEALTH_UNHEALTHY_TIMEOUT_MS = 60_000L;
    /** 网络切换事件在此窗口内合并，避免 Wi-Fi/蜂窝抖动触发多次打洞。 */
    private static final long NETWORK_STABLE_WINDOW_MS = 8_000L;
    /** 同一网络的系统联网验证可能短暂抖动，宽限后再确认隧道失效。 */
    private static final long NETWORK_CAPABILITY_LOSS_GRACE_MS = 15_000L;
    private static final int NETWORK_RECOVERY_MAX_ATTEMPTS = 4;
    private static final long[] NETWORK_RECOVERY_BACKOFF_MS = {3_000L, 6_000L, 12_000L};
    private static final int SPEED_TEST_PORT = 48084;
    /** 对齐桌面端：上传、下载各自独立测速 6 秒。 */
    private static final int SPEED_TEST_DURATION_SEC = 6;
    private static final int SPEED_TEST_PING_COUNT = 5;
    /**
     * 测速总超时。单方向上限对齐桌面 speed_test.rs（6s 测速 + 15s 余量 = 21s），
     * 双方向合计上限 42s，加上 5 次 RTT 与两次 SpeedStart/SpeedReady 握手，取 60s
     * 避免高延迟移动网络下正常测速被提前截断。
     */
    private static final int SPEED_TEST_TOTAL_TIMEOUT_SEC = 60;
    /** 服务端业务错误码：设备不在线（response.CodeDeviceOffline）。 */
    private static final int CODE_DEVICE_OFFLINE = 1054;

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    /** 非 native 控制任务不能堵住断链清理队列（测速最长可等待 30 秒）。 */
    private final ExecutorService controlExecutor = Executors.newSingleThreadExecutor();
    private final ExecutorService attemptCleanupExecutor = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.ConcurrentLinkedQueue<HealthSessionController.Session> pendingPeerStops = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private ApiClient apiClient;
    private SessionStore sessionStore;

    // 当前隧道状态（评审 round 7 阻塞 2：唯一当前状态快照收敛到 TunnelStateCommit
    // 协调器——activeState/activeMessage 可变字段移除，状态读取一律经
    // currentState()/currentCommit()，杜绝锁外覆写与混读）。
    private volatile boolean tcpRetryRecommended;
    private volatile boolean symmetricNatHelpRecommended;
    private volatile String selectedNetwork = "";
    private volatile String myVirtualIp = "";
    private volatile String peerVirtualIp = "";
    /** 对端协商下发的健康端口（C2）：桌面端当前下发 41119；旧版本未下发该字段
     *  或下发非法值时回退 {@link HealthPortNegotiation#LEGACY_HEALTH_PORT}(48082)。
     *  主动端作为 client 连接被动端「peer_virtual_ip:此端口」建立健康长连接，
     *  对齐桌面 p2p.rs 的 active_health_session：connect→Hello→HelloAck→Ping/Pong。 */
    private volatile int peerHealthPort = HealthPortNegotiation.LEGACY_HEALTH_PORT;
    private volatile String exposedLan = "";
    /** 首次进入 CONNECTED 的时间戳（ms），断开后清零。对齐桌面 connected_at 语义。 */
    private volatile long connectedAtMs = 0;

    // 流量统计（累计值，处理 WG rekey 清零）
    private volatile long cumulativeRx = 0;
    private volatile long cumulativeTx = 0;
    private volatile long lastSampleRx = 0;
    private volatile long lastSampleTx = 0;
    private volatile boolean trafficPolling = false;
    private final android.os.Handler trafficHandler = new android.os.Handler(android.os.Looper.getMainLooper());

    // 隧道健康检查 client：主动端连接被动端 server，维持心跳让被动端 watchdog 不误判。
    // Android VpnService 入站 TCP 到不了本地 ServerSocket（已知限制），故主动端只能做 client。
    //
    // 健康会话状态机（评审 round 3 阻塞 1）：会话快照、绑定线程、socket、握手标记、
    // RTT、失败原因、测速待认领请求的全部读写收敛进 HealthSessionController 单一内部
    // 锁，且所有状态写入带会话身份校验——旧代次线程（暂停恢复后的 RTT 重置、旧 Pong
    // 更新、旧 watchdog 超时停机）醒来后发现会话已被替换，状态写入全部被拒绝，绝不
    // 污染新会话状态。时钟注入 SystemClock::elapsedRealtime（单调时钟，不受系统时间
    // 校准影响）。
    private final HealthSessionController healthController =
            new HealthSessionController(SystemClock::elapsedRealtime);
    /**
     * Foreground Service 只降低被杀概率，并不保证 Doze 时 CPU 继续调度。
     * 隧道存在时持有 partial wakelock，保证 WG keepalive 与健康心跳能实际运行。
     */
    private PowerManager.WakeLock tunnelWakeLock;
    private boolean tunnelWakeLockTimed = false;

    // 底层网络变化与自动恢复状态。NetworkRecoveryPolicy 自身同步，可跨 callback/executor 使用。
    private final Handler networkHandler = new Handler(Looper.getMainLooper());
    private final NetworkRecoveryPolicy networkRecovery =
            new NetworkRecoveryPolicy(NETWORK_STABLE_WINDOW_MS);
    private ConnectivityManager connectivityManager;
    private ConnectivityManager.NetworkCallback networkCallback;
    private Runnable pendingRecoveryRunnable;
    private Runnable pendingCapabilityLossRunnable;
    private volatile long observedNetworkHandle = -1L;
    private final Map<Long, UnderlyingNetworkState> underlyingNetworks = new ConcurrentHashMap<>();
    private volatile boolean automaticRecoveryInProgress = false;
    private volatile boolean manualStopRequested = false;
    private volatile TraversalClient activeTraversal;
    /** 覆盖 ACTION_START 入队到 PREPARING 状态发布之间的窄窗口，避免重复启动排入第二个任务。 */
    private final AtomicBoolean manualStartQueued = new AtomicBoolean(false);
    private volatile StopClaimGate.Owner activeAttempt = new StopClaimGate.Owner(0, Long.MIN_VALUE);
    // Android 的 stopSelfResult 接受最新投递的 startId，包括 QUERY 等非建链请求。
    private int latestDeliveredStartId;
    private volatile StopClaimGate.Owner pendingStopIntent;
    private final StopClaimGate stopClaimGate = new StopClaimGate(networkRecovery, executor);
    /** 状态提交顺序协调器（评审 round 6 阻塞 2 / round 7 阻塞 1、2、3）：协调监视器即 networkRecovery 本身——代次推进/同步取消失效/成功提交共用同一短串行点；唯一当前状态快照 + 不可变派发快照 + 通知动作随提交条目。 */
    private final TunnelStateCommit tunnelStateCommit = new TunnelStateCommit(networkRecovery);
    private volatile long recoveryTargetDeviceId = 0;
    private volatile String recoveryTargetDeviceUuid = "";
    private volatile String recoveryTargetDeviceName = "";
    private volatile Thread tunnelWorkerThread;

    private static final class RecoverySupersededException extends Exception {
        RecoverySupersededException() {
            super("network recovery superseded");
        }
    }

    private static final class UnderlyingNetworkState {
        final Network network;
        final String fingerprint;
        final boolean usable;
        final int preference;

        UnderlyingNetworkState(Network network, String fingerprint, boolean usable, int preference) {
            this.network = network;
            this.fingerprint = fingerprint;
            this.usable = usable;
            this.preference = preference;
        }
    }

    private static final class SpeedTestRequest {
        final CountDownLatch completed = new CountDownLatch(1);
        String resultJson = "";
        String error = "";
    }

    // native 资源句柄
    private volatile String goncHandleId = "";
    private volatile String peerPubkeyHex = "";
    private volatile boolean wgRunning = false;
    // TUN fd 不再有服务级字段（评审 round 2 建议 7）：原 fd 生命周期收敛在
    // 建链流程的局部 PFD 上（TunFdHandoff 保证 wgStart 调用结束后恰一次关闭）；
    // 副本归 Go（WgStartWithBorrowedTunFd 内部 dup，WgStop 关闭副本）。

    @Override
    public void onCreate() {
        super.onCreate();
        // START_STICKY 进程重建不经 MainActivity，Service 侧必须自行注入应用上下文，
        // 否则重建后 deviceName() 读不到系统设备名（审计 B-13）。
        DeviceIdentity.init(getApplicationContext());
        sessionStore = new SessionStore(this);
        apiClient = new ApiClient(sessionStore);
        ensureChannel();
        // 注册 protect 回调：gonc 创建的 socket 必须 protect，否则 VPN 回环。
        PunchNative.nativeSetProtectCallback(new PunchNative.ProtectCallback() {
            @Override public boolean setMulticastEnabled(boolean enabled) {
                return upnpDiscovery.setActive(enabled);
            }
            @Override
            public boolean protect(int fd) {
                return protectAndBindSocket(fd);
            }
        });
        registerUnderlyingNetworkCallback();
        DiagLog.attach(this);
        Log.i(TAG, "WgvpnService created, protect callback registered");
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        latestDeliveredStartId = startId;
        if (intent == null) {
            return START_NOT_STICKY;
        }
        String action = intent.getAction();
        if (ACTION_STOP.equals(action)) {
            enqueueStopTunnel("用户已断开隧道");
            return START_NOT_STICKY;
        }
        if (ACTION_QUERY.equals(action)) {
            emitStatusOnly();
            stopIfNoTunnelWork();
            return START_NOT_STICKY;
        }
        if (ACTION_TEST_SPEED.equals(action)) {
            startSpeedTest();
            stopIfNoTunnelWork();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (TunnelState.isActive(currentState()) || automaticRecoveryInProgress
                    || !manualStartQueued.compareAndSet(false, true)) {
                // startService 可能因双击、Activity 重建或重试被重复调用。已有隧道时只回放状态，
                // 绝不能让第二个任务进入后把第一个活动隧道标成 FAILED 并 stopSelf。
                emitStatusOnly();
                return START_STICKY;
            }
            long deviceId = intent.getLongExtra(EXTRA_DEVICE_ID, 0);
            String deviceUuid = intent.getStringExtra(EXTRA_DEVICE_UUID);
            String deviceName = intent.getStringExtra(EXTRA_DEVICE_NAME);
            TunnelStateCommit.Commit preparing;
            synchronized (networkRecovery) {
                if (healthController.isDestroyed()) {
                    manualStartQueued.set(false);
                    return START_NOT_STICKY;
                }
                long generation = networkRecovery.generation();
                activeAttempt = new StopClaimGate.Owner(startId, generation);
                manualStopRequested = false;
                pendingStopIntent = null;
                recoveryTargetDeviceId = deviceId;
                recoveryTargetDeviceUuid = deviceUuid == null ? "" : deviceUuid;
                recoveryTargetDeviceName = deviceName == null ? "" : deviceName;
                healthController.beginTunnelAttempt(generation);
                preparing = tunnelStateCommit.openNewAttempt(generation, TunnelState.PREPARING,
                        "正在准备连接", "", "", "",
                        currentBroadcastPayload(), TunnelStateCommit.NotificationAction.UPDATE);
                startTunnel(deviceId, deviceUuid, deviceName, false, activeAttempt);
            }
            // 旧终态先派发，新尝试的后续状态在前台启动后派发。
            drainStateCommits(preparing);
            startForeground(NOTIFICATION_ID, notification("正在连接对方电脑", deviceName));
            return START_STICKY;
        }
        return START_NOT_STICKY;
    }

    private void stopIfNoTunnelWork() {
        if (TunnelState.isTerminal(currentState()) && !automaticRecoveryInProgress
                && !manualStartQueued.get()) {
            StopClaimGate.Owner pending = pendingStopIntent;
            stopServiceOnMain(pending == null ? activeAttempt : pending);
        }
    }

    // 不覆盖 onBind（评审 round 2 阻塞 2）：VpnService 依赖 onBind 返回
    // SERVICE_INTERFACE 的 binder，系统据此回调 onRevoke() 触发串行停机与
    // 副本关闭；恒返回 null 会阻断该路径。基类实现已覆盖此职责，保持原样。

    @Override
    public void onDestroy() {
        // 评审 round 4 阻塞 3 / round 8 阻塞 1：服务实例正在销毁——markDestroyed +
        // 手动停止标志 + 代次取消收进同一 synchronized(networkRecovery) 临界区
        // （与 commitConnected 共用监视器），永久拒绝健康会话安装，旧建链线程迟到
        // 的 install(session) 在锁内被拒绝，绝不占用槽位。
        destroyNetworkRecovery();
        pendingStopIntent = null;
        unregisterUnderlyingNetworkCallback();
        // onDestroy 可能在三种情况下触发：
        //  (a) startTunnel 的 catch 块主动 stopSelf() —— 此时唯一当前状态快照已是
        //      FAILED，cleanupNative/emit/前台通知动作都已在 catch 路径完成。这里若再
        //      stopTunnel，会 emit(STOPPED) 把 FAILED 通知覆盖成「服务已停止」，用户
        //      永远看不到真实失败原因。
        //  (b) ACTION_STOP / onRevoke 主动 stopSelf() —— 此时已是 STOPPED，再 stopTunnel 是冗余。
        //  (c) CONNECTED 等活跃态时被系统强杀 —— 此时 native 资源仍需清理，且应回到 STOPPED。
        // 因此：仅在隧道仍活跃时才完整 stopTunnel；已是终态(FAILED/STOPPED/IDLE/ABORTED)则只清 native，
        // 不再 emit，避免覆盖 catch 已设置的真实失败状态。
        boolean alreadyTerminal = TunnelState.isTerminal(currentState());
        Log.i(TAG, "onDestroy: state=" + currentState()
                + (alreadyTerminal ? " (terminal, cleanup native only)" : " (active, full stopTunnel)"));
        // 评审 round 8 阻塞 2b：取消端串行清理负责摘除旧建链线程可能已取得的轮询与
        // 唤醒锁——stopTrafficPolling 停轮询、releaseTunnelWakeLock 释放唤醒锁（与下方
        // executor 清理任务的 cleanupNative 释放互为幂等双保险；旧建链线程的副作用启动
        // 受 isCurrentCommit/代次门控，此处摘除兜住「检查后才取消」的窗口）。
        stopTrafficPolling();
        releaseTunnelWakeLock();
        stopHealthClient();
        if (!alreadyTerminal) {
            connectedAtMs = 0;
            resetTunnelCounters();
            // 评审 round 7 阻塞 3：STOPPED 提交自带 DISMISS_FOREGROUND 动作——前景
            // 撤销与广播在下方主线程同步 drain 中完成（onDestroy 运行在主线程），
            // 退出前保证派发完毕。
            emit(TunnelState.STOPPED, "服务已停止", "", "", "",
                    TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
        }
        // 评审 round 7 阻塞 3：onDestroy 运行在主线程——同步执行一次有序派发：所有
        // 已提交状态（含 STOPPED 的前景撤销与广播）按提交顺序在退出前派发完毕；
        // 其后 executor 排队清理任务的迟到提交由 Handler 异步 drain 派发（进程级
        // Looper，依然可靠）。
        drainStateCommits();
        // gomobile / WireGuard 的创建与销毁必须在同一个串行 executor 上发生。
        // 系统可能在 native 调用尚未返回时销毁 Service；将最终清理排到队尾可避免
        // wgStart/stopUdpTunnel/wgStop 并发访问 native 全局状态。shutdown() 会执行完队列。
        try {
            executor.execute(() -> {
                // 评审 round 4 阻塞 3：执行点摘除——原子移除残留的健康会话
                // （onDestroy 同步 stopHealthClient 与本任务执行之间，旧建链线程
                // 可能又尝试过安装；markDestroyed 已在锁级拒绝，此为双保险）。
                // 评审 round 9 阻塞 2：本串行清理任务排在旧建链任务之后——旧建链线程
                // 若已通过副作用检查并在 onDestroy 同步 stopTrafficPolling() 之后迟到
                // 调 startTrafficPolling()（置回 trafficPolling=true 并投递延时采样），
                // 此处再次同步停轮询（清标志 + removeCallbacks 移除迟到采样回调），
                // 确保轮询最终被清除、清理与启动收口于同一 native 串行队列。
                stopTrafficPolling();
                stopHealthClient();
                cleanupNative();
                try { PunchNative.nativeSetProtectCallback(null); }
                finally { upnpDiscovery.close(); }
            });
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "native cleanup executor already closed", e);
            upnpDiscovery.close();
        }
        executor.shutdown();
        controlExecutor.shutdownNow();
        attemptCleanupExecutor.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRevoke() {
        enqueueStopTunnel("VPN 权限已被撤销");
    }

    /** 监听所有非 VPN 底层网络，避免 VpnService 建立后应用默认网络变成 VPN 而遮蔽物理网络回调。 */
    private void registerUnderlyingNetworkCallback() {
        connectivityManager = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
        if (connectivityManager == null || networkCallback != null) {
            return;
        }
        networkCallback = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                // Android O+ 保证随后按序回调 capabilities；在那里使用回调参数建快照，
                // 避免在 onAvailable 中同步查询产生竞态。
            }

            @Override
            public void onCapabilitiesChanged(Network network, NetworkCapabilities capabilities) {
                updateUnderlyingNetwork(network, capabilities, "capabilities_changed");
            }

            @Override
            public void onLost(Network network) {
                underlyingNetworks.remove(network.getNetworkHandle());
                selectBestUnderlyingNetwork("lost");
            }
        };
        try {
            // 在注册回调前先用当前 active network 建立基线；这是回调之外的同步快照。
            Network activeNetwork = connectivityManager.getActiveNetwork();
            if (activeNetwork != null) {
                NetworkCapabilities capabilities =
                        connectivityManager.getNetworkCapabilities(activeNetwork);
                if (capabilities != null
                        && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
                    updateUnderlyingNetwork(activeNetwork, capabilities, "initial");
                }
            }
            NetworkRequest request = new NetworkRequest.Builder()
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                    .build();
            connectivityManager.registerNetworkCallback(request, networkCallback, networkHandler);
        } catch (RuntimeException e) {
            Log.w(TAG, "register underlying network callback failed: " + e.getMessage());
            networkCallback = null;
        }
    }

    private void unregisterUnderlyingNetworkCallback() {
        if (connectivityManager != null && networkCallback != null) {
            try {
                connectivityManager.unregisterNetworkCallback(networkCallback);
            } catch (RuntimeException e) {
                Log.w(TAG, "unregisterNetworkCallback failed: " + e.getMessage());
            }
        }
        networkCallback = null;
        underlyingNetworks.clear();
    }

    private void updateUnderlyingNetwork(Network network, NetworkCapabilities capabilities,
                                         String reason) {
        if (network == null || capabilities == null
                || !capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) {
            return;
        }
        boolean usable = capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                && capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED);
        underlyingNetworks.put(network.getNetworkHandle(), new UnderlyingNetworkState(
                network, buildNetworkFingerprint(network, capabilities), usable,
                networkPreference(capabilities)));
        selectBestUnderlyingNetwork(reason);
    }

    private void selectBestUnderlyingNetwork(String reason) {
        UnderlyingNetworkState best = null;
        for (UnderlyingNetworkState candidate : underlyingNetworks.values()) {
            if (best == null
                    || (candidate.usable && !best.usable)
                    || (candidate.usable == best.usable
                    && candidate.preference > best.preference)) {
                best = candidate;
            }
        }
        if (best == null) {
            observedNetworkHandle = -1L;
            handleNetworkObservation("none", false, reason);
            return;
        }
        observedNetworkHandle = best.network.getNetworkHandle();
        handleNetworkObservation(best.fingerprint, best.usable, reason);
    }

    private static int networkPreference(NetworkCapabilities capabilities) {
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) return 300;
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return 200;
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) return 100;
        return 0;
    }

    private Network currentUnderlyingNetwork() {
        UnderlyingNetworkState state = underlyingNetworks.get(observedNetworkHandle);
        return state != null && state.usable ? state.network : null;
    }

    private Boolean underlyingIpv6Available() {
        try {
            Network network = currentUnderlyingNetwork();
            if (network == null || connectivityManager == null) return null;
            android.net.LinkProperties links = connectivityManager.getLinkProperties(network);
            if (links == null) return null;
            for (android.net.LinkAddress address : links.getLinkAddresses()) {
                if (address.getAddress() instanceof java.net.Inet6Address
                        && TraversalPolicy.usableIpv6(address.getAddress().getAddress())) return true;
            }
            return false;
        } catch (RuntimeException error) {
            return null;
        }
    }

    /** protect 负责绕过 VPN，bindSocket 负责确保 gonc 外层 UDP 真正走状态机选中的物理网络。 */
    private boolean protectAndBindSocket(int fd) {
        if (!protect(fd)) {
            return false;
        }
        Network network = currentUnderlyingNetwork();
        if (network == null) {
            Log.w(TAG, "socket protected without underlying network binding: fd=" + fd);
            return true;
        }
        ParcelFileDescriptor descriptor = null;
        try {
            descriptor = ParcelFileDescriptor.adoptFd(fd);
            network.bindSocket(descriptor.getFileDescriptor());
            Log.i(TAG, "socket bound to underlying network: fd=" + fd
                    + " network=" + network.getNetworkHandle());
            return true;
        } catch (Exception e) {
            Log.w(TAG, "bind socket to underlying network failed: fd=" + fd
                    + " error=" + e.getMessage());
            return false;
        } finally {
            if (descriptor != null) {
                // 仅借用 native fd，所有权必须还给 gonc，不能由 ParcelFileDescriptor 关闭。
                descriptor.detachFd();
            }
        }
    }

    private static String buildNetworkFingerprint(Network network, NetworkCapabilities capabilities) {
        String transport;
        if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
            transport = "wifi";
        } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) {
            transport = "cellular";
        } else if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) {
            transport = "ethernet";
        } else {
            transport = "other";
        }
        // Network handle 在 Wi-Fi/蜂窝切换、断开重连时都会换代；不把 LinkProperties
        // 纳入指纹，避免 onAvailable 后地址逐步补齐被误判为第二次网络切换。
        return network.getNetworkHandle() + "|" + transport;
    }

    private void handleNetworkObservation(String fingerprint, boolean usable, String reason) {
        boolean active = TunnelState.isActive(currentState()) || automaticRecoveryInProgress;
        NetworkRecoveryPolicy.Observation observation = networkRecovery.observe(
                fingerprint, usable, active, SystemClock.elapsedRealtime());
        Log.i(TAG, "underlying network " + reason + ": fingerprint=" + fingerprint
                + " usable=" + usable + " observation=" + observation);
        if (observation == NetworkRecoveryPolicy.Observation.USABILITY_CHANGED) {
            if (usable) {
                cancelCapabilityLossGrace();
            } else if (active && !manualStopRequested) {
                scheduleCapabilityLossGrace(reason);
            }
            return;
        }
        if (observation != NetworkRecoveryPolicy.Observation.RECOVERY_REQUIRED
                || manualStopRequested) {
            return;
        }
        cancelCapabilityLossGrace();
        beginNetworkRecovery(reason);
    }

    private void scheduleCapabilityLossGrace(String reason) {
        synchronized (networkRecovery) {
            if (manualStopRequested) {
                return;
            }
            cancelCapabilityLossGrace();
            pendingCapabilityLossRunnable = () -> {
                boolean active = TunnelState.isActive(currentState()) || automaticRecoveryInProgress;
                NetworkRecoveryPolicy.Observation confirmed = networkRecovery.confirmUnusable(
                        active, SystemClock.elapsedRealtime());
                if (confirmed == NetworkRecoveryPolicy.Observation.RECOVERY_REQUIRED
                        && !manualStopRequested) {
                    beginNetworkRecovery(reason + "_grace_expired");
                }
            };
            networkHandler.postDelayed(
                    pendingCapabilityLossRunnable, NETWORK_CAPABILITY_LOSS_GRACE_MS);
        }
        Log.i(TAG, "underlying network capability loss grace started: reason=" + reason);
    }

    private void cancelCapabilityLossGrace() {
        synchronized (networkRecovery) {
            if (pendingCapabilityLossRunnable != null) {
                networkHandler.removeCallbacks(pendingCapabilityLossRunnable);
                pendingCapabilityLossRunnable = null;
            }
        }
    }

    /** 网络变化后旧 NAT 映射不可再信任：立即降级并串行清理，稳定后重新完整打洞。 */
    private void beginNetworkRecovery(String reason) {
        long generation;
        boolean recoveryStarted;
        // 评审 round 10 阻塞 3a / round 11 细节 3：恢复前置资格核对 + 提交 DEGRADED +
        // 标记恢复状态/解除当前连接武装在同一 synchronized(networkRecovery) 临界区内原子
        // 完成。DEGRADED 经 emitGuarded/commitForAttempt 核对「唯一快照未处终态 && 实时
        // 代次 == generation && !manualStopRequested && !destroyed」；onRevoke/onDestroy
        // 已并行取消并登记 STOPPED、或手动停止/销毁/终态已提交时拒绝——立即返回放弃：
        // 不标记恢复状态、不解除武装、不排清理、不注册网络回调（绝不在 STOPPED 后覆盖为
        // DEGRADED/UPDATE，绝不对已取消/销毁的实例排恢复清理）——提交被拒路径真正零状态
        // 变更。markCancelled 移到 DEGRADED 提交成功之后（仅提交成功才解除当前连接武装）。
        synchronized (networkRecovery) {
            generation = networkRecovery.generation();
            recoveryStarted = emitGuarded(generation,
                    () -> !manualStopRequested && !healthController.isDestroyed(),
                    TunnelState.DEGRADED, "网络已变化，正在等待网络稳定", "", "", "",
                    TunnelStateCommit.NotificationAction.UPDATE);
            if (recoveryStarted) {
                healthController.markCancelled();
                automaticRecoveryInProgress = true;
                connectedAtMs = 0;
            }
        }
        if (!recoveryStarted) {
            Log.i(TAG, "network recovery abandoned (manual stop / destroyed / terminal / generation advanced): "
                    + reason);
            return;
        }
        interruptTunnelWorker();
        stopTrafficPolling();
        // 评审 round 5 清理项 3：待认领测速请求已由下方 stopHealthClient 的
        // beginStop 在同一锁内原子捕获并取消（StopTargets 携带），无需单独取走。
        stopHealthClient();

        executor.execute(() -> {
            // 评审 round 4 阻塞 3：执行点摘除——原子移除本次恢复所属的健康会话
            // （含本方法进入后旧建链线程的迟到安装），确保后续新连接尝试的
            // install 不会因槽位被占而失败。
            // 评审 round 9 阻塞 2：本串行清理任务排在旧建链任务之后——旧建链线程若
            // 已迟到调 startTrafficPolling()，此处再次同步停轮询（清标志 + 移除迟到
            // 采样回调），确保恢复清理收口轮询。
            stopTrafficPolling();
            stopHealthClient();
            cleanupNative();
            resetTunnelCounters();
            if (networkRecovery.isCurrent(generation) && !manualStopRequested) {
                // 最多持有两分钟，覆盖稳定窗口和常规重试；长期无网络时自动释放。
                acquireTunnelWakeLock(120_000L);
            }
        });
        scheduleStableNetworkRecovery(generation);
        Log.i(TAG, "network recovery scheduled: generation=" + generation + " reason=" + reason);
    }

    private void scheduleStableNetworkRecovery(long generation) {
        synchronized (networkRecovery) {
            if (manualStopRequested || !networkRecovery.isCurrent(generation)) {
                return;
            }
            if (pendingRecoveryRunnable != null) {
                networkHandler.removeCallbacks(pendingRecoveryRunnable);
            }
            pendingRecoveryRunnable = () -> {
                if (manualStopRequested || !networkRecovery.isCurrent(generation)) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                if (!networkRecovery.canStart(generation, now)) {
                    if (!networkRecovery.usable()) {
                        // 评审 round 9 阻塞 3a：恢复等待 DEGRADED 受守卫提交。
                        emitGuarded(generation,
                                () -> !manualStopRequested && !healthController.isDestroyed(),
                                TunnelState.DEGRADED, "等待可用网络", "", "", "",
                                TunnelStateCommit.NotificationAction.UPDATE);
                    }
                    return;
                }
                enqueueAutomaticRecovery(generation);
            };
            networkHandler.postDelayed(pendingRecoveryRunnable, NETWORK_STABLE_WINDOW_MS);
        }
    }

    private void enqueueAutomaticRecovery(long generation) {
        synchronized (networkRecovery) {
            if (recoveryTargetDeviceId <= 0 || manualStopRequested
                    || !networkRecovery.isCurrent(generation)) {
                return;
            }
            int attempt = networkRecovery.nextAttempt(generation);
            if (attempt <= 0 || !emitGuarded(generation,
                    () -> !manualStopRequested && !healthController.isDestroyed(),
                    TunnelState.DEGRADED,
                    "网络已稳定，正在重新建立隧道（" + attempt + "/"
                            + NETWORK_RECOVERY_MAX_ATTEMPTS + "）", "", "", "",
                    TunnelStateCommit.NotificationAction.UPDATE)) {
                return;
            }
            if (activeAttempt.generation != generation) {
                activeAttempt = new StopClaimGate.Owner(activeAttempt.startId, generation);
            }
            healthController.beginTunnelAttempt(generation);
            startTunnel(recoveryTargetDeviceId, recoveryTargetDeviceUuid,
                    recoveryTargetDeviceName, true, activeAttempt);
        }
    }

    private void handleAutomaticRecoveryFailure(StopClaimGate.Owner owner, Exception error) {
        long generation = owner.generation;
        if (!networkRecovery.isCurrent(generation) || manualStopRequested) {
            return;
        }
        int completedAttempt = networkRecovery.currentAttempt(generation);
        if (completedAttempt >= NETWORK_RECOVERY_MAX_ATTEMPTS) {
            // 评审 round 10 阻塞 3b：恢复耗尽原子认领——在同一短的 synchronized(networkRecovery)
            // 临界区内复核「实时恢复代次匹配 + !manualStopRequested && !destroyed + 唯一
            // 快照未处终态 + 重试次数已耗尽」，原子执行 markCancelledForAttempt(本恢复代次)
            // + networkRecovery.cancel() + 登记本尝试 FAILED/NOTIFY_AND_DETACH 终态；若抢先
            // 被取消/销毁（代次推进/终态已提交/手动停止/销毁）则放弃（exhaustionClaimed=false，
            // 不登记终态、不停止服务）。停止/广播/清理在锁外。
            boolean exhaustionClaimed;
            synchronized (networkRecovery) {
                TunnelStateCommit.Commit current = tunnelStateCommit.currentCommit();
                exhaustionClaimed = networkRecovery.isCurrent(generation)
                        && !manualStopRequested
                        && !healthController.isDestroyed()
                        && (current == null || !current.terminal)
                        && networkRecovery.currentAttempt(generation) >= NETWORK_RECOVERY_MAX_ATTEMPTS;
                if (exhaustionClaimed) {
                    healthController.markCancelledForAttempt(generation);
                    automaticRecoveryInProgress = false;
                    networkRecovery.cancel();
                    // FAILED 提交自带 NOTIFY_AND_DETACH 动作——主线程有序 drain 更新通知
                    // 内容并退下前台（通知保留，用户看到真实失败原因）；native/回调线程
                    // 不再直接调用 stopForeground。恢复耗尽的 teardown 终态作为本恢复
                    // 所有者的结果提交（认领已在锁内核对全部资格）。
                    emit(TunnelState.FAILED, "网络恢复失败：" + safeErrorMessage(error), "", "", "",
                            TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH);
                }
            }
            if (exhaustionClaimed) {
                stopServiceForAttempt(owner);
            }
            return;
        }
        long delay = NETWORK_RECOVERY_BACKOFF_MS[Math.min(
                Math.max(0, completedAttempt - 1), NETWORK_RECOVERY_BACKOFF_MS.length - 1)];
        acquireTunnelWakeLock(120_000L);
        synchronized (networkRecovery) {
            if (!emitGuarded(generation,
                    () -> !manualStopRequested && !healthController.isDestroyed(),
                    TunnelState.DEGRADED,
                    "隧道恢复失败，" + (delay / 1000) + " 秒后重试", "", "", "",
                    TunnelStateCommit.NotificationAction.UPDATE)) {
                return;
            }
            if (pendingRecoveryRunnable != null) {
                networkHandler.removeCallbacks(pendingRecoveryRunnable);
            }
            pendingRecoveryRunnable = () -> {
                if (networkRecovery.usable()) {
                    enqueueAutomaticRecovery(generation);
                }
            };
            networkHandler.postDelayed(pendingRecoveryRunnable, delay);
        }
    }

    private void cancelRecoveryLocked() {
        manualStopRequested = true;
        automaticRecoveryInProgress = false;
        networkRecovery.cancel();
        cancelCapabilityLossGrace();
        if (pendingRecoveryRunnable != null) {
            networkHandler.removeCallbacks(pendingRecoveryRunnable);
            pendingRecoveryRunnable = null;
        }
    }

    private void destroyNetworkRecovery() {
        synchronized (networkRecovery) {
            healthController.markDestroyed();
            cancelRecoveryLocked();
        }
        interruptTunnelWorker();
    }

    private static String safeErrorMessage(Exception error) {
        String message = error.getMessage();
        return message == null || message.isEmpty() ? "未知错误" : message;
    }

    private void interruptTunnelWorker() {
        TraversalClient active = activeTraversal;
        if (active != null) active.cancelSignal();
        Thread worker = tunnelWorkerThread;
        if (worker != null && worker != Thread.currentThread()) {
            worker.interrupt();
        }
    }

    private void resetTunnelCounters() {
        connectedAtMs = 0;
        cumulativeRx = 0;
        cumulativeTx = 0;
        lastSampleRx = 0;
        lastSampleTx = 0;
        healthController.resetLatency();
    }

    /** 调用方在 networkRecovery 锁内绑定并武装尝试，再提交建链任务。 */
    private void startTunnel(long targetDeviceId, String targetDeviceUuid, String targetName,
                             boolean automaticRecovery, StopClaimGate.Owner owner) {
        long expectedGeneration = owner.generation;
        executor.execute(() -> {
            synchronized (networkRecovery) {
                tunnelWorkerThread = Thread.currentThread();
            }
            // 提到 try 外，供 catch 块失败上报使用（opened 在 p2p/open 成功后赋值）。
            ApiClient.OpenResult opened = null;
            WsConnection attemptWs = null;
            String activeAttemptId = null;
            boolean attemptStarted = false;
            boolean peerReportedFailure = false;
            TraversalClient traversal = null;
            // 跨 attempt 累计诊断信息，供最终 p2p/end 上报和失败提示使用。
            String lastLocalNat = "";
            String lastRemoteNat = "";
            String lastTraversalPlan = "";
            String lastTraversalSelection = "";
            String lastSelectedNetwork = "";
            java.util.List<String> allAttemptedNetworks = new java.util.ArrayList<>();
            // p2p/end 任务耗时：单调时钟，从任务开始到最终结果（成功/失败/取消）。
            final long startedAtMs = android.os.SystemClock.elapsedRealtime();
            ConnectionPreferences connectionPreferences = ConnectionPreferences.load(this);
            DeviceItem targetItem = new DeviceItem(targetDeviceId, targetName, "", "",
                    targetDeviceUuid, "online", "", "", 3389);
            try {
                tcpRetryRecommended = false;
                symmetricNatHelpRecommended = false;
                selectedNetwork = "";
                DiagLog.i(TAG, "==== connect session start target=" + targetName + "(" + targetDeviceId + ")"
                        + (automaticRecovery ? " mode=auto-recovery" : ""));
                Session session = sessionStore.require();
                long accountGeneration = sessionStore.accountGeneration();

                // 单隧道约束：已有「其他尝试」的活动隧道则拒绝（isActive 不含 STOPPED）。
                // 评审 round 9 阻塞 3b：本尝试在 ACTION_START 打开的初始非终态（快照代次
                // == expectedGeneration）不视为已存在的隧道——快速重启的新尝试不会被误拒；
                // 代次不符的活动快照才属于其他尝试的既有隧道。
                TunnelStateCommit.Commit currentCommit = tunnelStateCommit.currentCommit();
                if (!automaticRecovery && TunnelState.isActive(currentState())
                        && currentCommit != null && currentCommit.generation != expectedGeneration) {
                    emitStatusOnly();
                    return;
                }
                ensureStartGeneration(expectedGeneration);

                // 生成/加载 WG 密钥对
                emitProgress(expectedGeneration, TunnelState.PREPARING, "正在准备密钥和打洞请求", "", "", "");
                String privateKeyHex = session.wgPrivateKeyHex;
                String publicKeyHex = session.wgPublicKeyHex;
                if (privateKeyHex.isEmpty() || publicKeyHex.isEmpty()) {
                    Keypair kp = Libwgmobile.generateKeypair();
                    privateKeyHex = kp.getPrivateKeyHex();
                    publicKeyHex = kp.getPublicKeyHex();
                    session = sessionStore.updateWgKeypairIfCurrent(
                            accountGeneration, privateKeyHex, publicKeyHex);
                }

                // 建链前先等待 WS 信令通道就绪（对齐桌面端 active_jobs.rs::wait_for_tunnel_signal），
                // 避免刚切回前台或弱网重连窗口立刻因 WS 未就绪或本机离线（code=1054）失败。
                WsConnection ws = WsConnection.get(this);
                attemptWs = ws;
                waitForWsSignalReady(ws, session, expectedGeneration, "");

                // 向服务端发起 p2p/open 鉴权（新协议，返回 connection_id/access_grant）
                emitProgress(expectedGeneration, TunnelState.PREPARING, "正在向服务端申请隧道", "", "", "");
                String clientJobId = ApiClient.buildClientJobId(targetDeviceId);
                opened = openP2PWithRetry(clientJobId, targetItem, expectedGeneration);
                ensureStartGeneration(expectedGeneration);
                if (opened.connectionId.isEmpty() || opened.accessGrant.isEmpty()) {
                    throw new AppException(ErrorCodes.NativeDecodeInvalidPayload, "p2p/open 未返回有效的 connection_id 或 access_grant");
                }
                Log.i(TAG, "p2p/open ok: connection_id=" + opened.connectionId + " log_id=" + opened.logId);
                DiagLog.i(TAG, "p2p/open ok connection_id=" + opened.connectionId + " log_id=" + opened.logId);
                // 用服务端返回的 target_remote_access 修正 targetItem（协议/端口跟随被控端，
                // macOS 为 vnc/5900，Windows/Linux 为 rdp/3389），后续上报与状态使用。
                targetItem = targetItem.withRemoteAccess(
                        opened.targetRemoteProtocol, true, opened.targetRdpPort);

                // 手动建链启用跨 attempt 自动重试（对齐桌面端 active_jobs.rs）；
                // 自动网络恢复由外层 NetworkRecoveryPolicy 管理重试次数，避免两层叠加。
                final int maxAttempts = automaticRecovery ? 1 : TunnelAttemptRetryPolicy.MANUAL_MAX_ATTEMPTS;
                final int reportedMaxAttempts = automaticRecovery ? NETWORK_RECOVERY_MAX_ATTEMPTS : maxAttempts;
                final int baseRecoveryAttempt = automaticRecovery
                        ? Math.max(1, networkRecovery.currentAttempt(expectedGeneration)) : 1;
                TunnelResult connectedTunnelResult = null;

                for (int attempt = 1; attempt <= maxAttempts; attempt++) {
                    final int reportedAttempt = automaticRecovery ? baseRecoveryAttempt : attempt;
                    final String attemptSuffix = TunnelAttemptRetryPolicy.attemptSuffix(attempt, maxAttempts);
                    activeAttemptId = null;
                    attemptStarted = false;
                    peerReportedFailure = false;
                    traversal = null;

                    try {
                        ensureStartGeneration(expectedGeneration);
                        waitForWsSignalReady(ws, session, expectedGeneration, attemptSuffix);

                        // 客户端生成 punch_token + attempt_id（每次 attempt 独立生成，对齐桌面端）
                        String punchToken = ApiClient.buildPunchToken(session.deviceId, targetDeviceId);
                        String attemptId = ApiClient.buildAttemptId(targetDeviceId, reportedAttempt);
                        activeAttemptId = attemptId;
                        Log.i(TAG, "generated attempt_id=" + attemptId
                                + " (" + reportedAttempt + "/" + reportedMaxAttempts + ")");

                        // 通过 WS 发 p2p_notify(attempt_start) 给被动端，等服务端 ack
                        emitProgress(expectedGeneration, TunnelState.EXCHANGING,
                                "正在通知对端准备隧道" + attemptSuffix, "", "", "");
                        traversal = new TraversalClient(ws, opened, targetDeviceId, attemptId,
                                connectionPreferences, this::underlyingIpv6Available,
                                () -> ensureStartGeneration(expectedGeneration));
                        activeTraversal = traversal;

                        // 注册被动端回应监听（attempt_ready、审批事件、attempt_failed）。
                        // approval_required 只表示“需要审批”，最终等待必须由
                        // approval_granted/denied/timeout 释放。
                        final java.util.concurrent.CountDownLatch readyLatch = new java.util.concurrent.CountDownLatch(1);
                        final java.util.concurrent.CountDownLatch approvalDecisionLatch = new java.util.concurrent.CountDownLatch(1);
                        final String[] readyResult = {"timeout", ""};
                        final AtomicReference<AppException> readyFailure = new AtomicReference<>();
                        final int[] readyRdpPort = {0};
                        final AtomicBoolean approvalRequired = new AtomicBoolean(false);
                        final AtomicReference<String> approvalResult = new AtomicReference<>("pending");
                        ws.setPeerNotifyListener((type, aid, rdpPort, approvalRequiredFromReady, expiresAt, error) -> {
                            if (!attemptId.equals(aid)) {
                                return;  // 忽略非本次 attempt 的回应
                            }
                            if ("attempt_ready".equals(type)) {
                                readyResult[0] = type;
                                readyRdpPort[0] = rdpPort;
                                // attempt_ready 是审批要求的权威来源；OR 保留极端情况下
                                // 先收到 approval_required 再收到 ready 的 fail-safe 状态。
                                approvalRequired.compareAndSet(false, approvalRequiredFromReady);
                                readyLatch.countDown();
                            } else if ("approval_required".equals(type)) {
                                approvalRequired.set(true);
                                Log.i(TAG, "approval_required received: expiresAt=" + expiresAt);
                                // 这里只记录要求，不释放最终审批等待。
                            } else if ("approval_granted".equals(type)
                                    || "approval_denied".equals(type)
                                    || "approval_timeout".equals(type)) {
                                approvalResult.set(type);
                                approvalDecisionLatch.countDown();
                            } else {
                                readyResult[0] = type;
                                readyFailure.set(error);
                                readyResult[1] = error != null ? error.getMessage() : "unknown";
                                readyLatch.countDown();
                            }
                        });

                        // 构造 attempt_start 消息体（嵌套 JSON 字符串，对齐桌面 P2PAttemptMessage::AttemptStart）
                        // 必须带上来源用户和设备展示信息；被动桌面端按 source_device_name
                        // 显示连接方设备名，缺失时只能退化为「设备 #<id>」。
                        // 对齐桌面 active_jobs.rs 的 P2PAttemptMessage::AttemptStart 构造。
                        JSONObject attemptData = new JSONObject();
                        attemptData.put("type", "attempt_start");
                        attemptData.put("protocol_version", 1);
                        attemptData.put("error_contract_version", ErrorCodes.CONTRACT_VERSION);
                        attemptData.put("client_job_id", clientJobId);
                        attemptData.put("attempt_id", attemptId);
                        attemptData.put("attempt", reportedAttempt);
                        attemptData.put("max_attempts", reportedMaxAttempts);
                        attemptData.put("punch_token", punchToken);
                        attemptData.put("source_user_id", opened.sourceUserId);
                        attemptData.put("source_username", opened.sourceUsername);
                        attemptData.put("source_email", opened.sourceEmail);
                        attemptData.put("source_device_name", DeviceIdentity.deviceName());
                        attemptData.put("source_device_alias", "");
                        attemptData.put("traversal_negotiation", traversal.negotiation());
                        attemptData.put("signal_transport", traversal.transportOffer());

                        String notifyMessageId = ApiClient.buildMessageId();
                        String notifyError = ws.sendNotifyWaitAckError(
                                opened.connectionId, targetDeviceId, notifyMessageId,
                                opened.accessGrant, attemptData.toString());
                        ensureStartGeneration(expectedGeneration);
                        if (notifyError != null) {
                            ws.setPeerNotifyListener(null);
                            String notifyMsg = ErrorCodes.SignalSendDisconnected.equals(notifyError)
                                    ? "WebSocket 未连接，无法发送打洞信令"
                                    : ErrorCodes.SignalSendTimeout.equals(notifyError)
                                    ? "发送打洞信令确认超时"
                                    : "打洞信令发送失败或被服务端拒绝";
                            throw new AppException(notifyError, notifyMsg);
                        }
                        attemptStarted = true;
                        Log.i(TAG, "p2p_notify acked, waiting attempt_ready");

                        // 等待被动端 attempt_ready（≤30 秒）
                        emitProgress(expectedGeneration, TunnelState.EXCHANGING,
                                "正在等待对端就绪" + attemptSuffix, "", "", "");
                        if (!readyLatch.await(PEER_READY_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                            ws.setPeerNotifyListener(null);
                            // 超时后通知被动端取消本次 attempt，避免被动端空等（对齐桌面 AttemptCancel）。
                            sendAttemptCancel(ws, opened, targetDeviceId, attemptId, "peer_prepare_timeout");
                            attemptStarted = false;
                            throw new AppException(ErrorCodes.ConnectionPeerPrepareTimeout,
                                    "等待对端准备超时（" + PEER_READY_TIMEOUT_SEC + " 秒）");
                        }
                        ensureStartGeneration(expectedGeneration);
                        if (!"attempt_ready".equals(readyResult[0])) {
                            peerReportedFailure = true;
                            if (readyFailure.get() != null) throw readyFailure.get();
                            throw new AppException(ErrorCodes.ConnectionPeerPrepareRejected,
                                    "对端准备失败：" + readyResult[1]);
                        }
                        traversal.negotiated(); // Explicit malformed versions must fail before key exchange.
                        traversal.configureSignal(session.deviceId, punchToken);
                        Log.i(TAG, "attempt_ready received: rdp_port=" + readyRdpPort[0] + ", starting gonc exchange");
                        DiagLog.i(TAG, "attempt_ready rdp_port=" + readyRdpPort[0]);

                        // gonc Exchange（密钥 + 虚拟 IP 交换，用上面生成的 punch_token）
                        emitProgress(expectedGeneration, TunnelState.EXCHANGING,
                                "正在交换密钥和虚拟 IP" + attemptSuffix, "", "", "");
                        // 构造 ExchangePayload JSON，必须包含桌面端 serde 反序列化要求的所有必需字段。
                        // 缺少这些字段会导致桌面端 ExchangePayload::parse 失败（attempt_failed）。
                        // 注意：pubkey 必须是 base64 编码（对齐桌面端），Android 的 WG 密钥是 hex，
                        // 需要转换。hex(64字符) -> 32字节 -> base64(44字符)。
                        //
                        // my_ip：主动端必须预计算并发送「期望的被动端虚拟 IP」作为 requested_ip，
                        // 对齐桌面端 choose_passive_ip_for_peer → passive_ip_for_device。
                        // 被动端 passive_ip_for_request 收到有效 requested_ip 会直接采用（不再哈希）。
                        // 若发 0，被动端会用自己的 device_id 哈希分配，导致与 Wintun 实际绑定 IP 不一致。
                        long ipStart = ipToU32(WGVPN_CIDR_PREFIX + IP_RANGE_START_OFFSET);
                        long ipEnd = ipToU32(WGVPN_CIDR_PREFIX + IP_RANGE_END_OFFSET);
                        long expectedPassiveIp = computePassiveIpForDevice(targetDeviceId, ipStart, ipEnd);
                        JSONObject sendPayload = new JSONObject();
                        sendPayload.put("pubkey", hexToBase64(publicKeyHex));
                        sendPayload.put("device_id", session.deviceId);
                        sendPayload.put("ip_range_start", ipStart);
                        sendPayload.put("ip_range_end", ipEnd);
                        sendPayload.put("assigned_ip", 0);
                        sendPayload.put("my_ip", expectedPassiveIp);
                        sendPayload.put("exposed_lan_cidrs", new JSONArray());

                        ExchangeResult exResult = traversal.exchange(punchToken, sendPayload.toString(), EXCHANGE_TIMEOUT_SEC);
                        DiagLog.i(TAG, "exchange timeout=" + EXCHANGE_TIMEOUT_SEC
                                + " -> ok=" + exResult.getOK() + " error=" + exResult.getError());
                        ensureStartGeneration(expectedGeneration);
                        if (!exResult.getOK()) {
                            throw new AppException(exResult.getErrorCode(), exResult.getError());
                        }

                        JSONObject recvPayload = new JSONObject(exResult.getRecvData());
                        long assignedIpU32 = recvPayload.optLong("assigned_ip", 0);
                        long myIpU32 = recvPayload.optLong("my_ip", 0);
                        // 被动端回传的 pubkey 是 base64（对齐桌面端），Android 的 WG 需要 hex 格式
                        peerPubkeyHex = base64ToHex(recvPayload.optString("pubkey", ""));
                        String assignedIp = u32ToIp(assignedIpU32);
                        String peerIp = u32ToIp(myIpU32);
                        if (assignedIp.equals("0.0.0.0") || peerIp.equals("0.0.0.0") || peerPubkeyHex.isEmpty()) {
                            throw new AppException(ErrorCodes.TraversalKeyExchangeInvalidPayload, "密钥交换返回的数据不完整");
                        }
                        myVirtualIp = assignedIp;
                        peerVirtualIp = peerIp;
                        exposedLan = "";
                        JSONArray lanArr = recvPayload.optJSONArray("exposed_lan_cidrs");
                        if (lanArr != null && lanArr.length() > 0) {
                            StringBuilder sb = new StringBuilder();
                            for (int i = 0; i < lanArr.length(); i++) {
                                if (i > 0) sb.append(",");
                                sb.append(lanArr.optString(i));
                            }
                            exposedLan = sb.toString();
                        }
                        // C2：严格解析对端下发的 health_port（评审 round 2 建议 4：仅接受
                        // 整数类型，拒绝字符串/小数/布尔/对象等隐式强转；缺失或 0 为正常
                        // 兼容回退，非法值回退旧端口并记 warning——规则见 HealthPortNegotiation）。
                        Object rawHealthPort = recvPayload.opt("health_port");
                        HealthPortNegotiation.Resolution healthPortResolution = HealthPortNegotiation.resolve(rawHealthPort);
                        peerHealthPort = healthPortResolution.port;
                        if (healthPortResolution.invalidAdvertised) {
                            // 评审 round 3 项 6：日志仅记录类型名与标量值（describeRaw），
                            // 绝不展开大型 JSONObject/JSONArray 容器。
                            Log.w(TAG, "health_port 对端下发非法值，回退旧端口: "
                                    + HealthPortNegotiation.describeRaw(rawHealthPort) + " using=" + peerHealthPort);
                        } else {
                            Log.i(TAG, "health_port negotiation: "
                                    + HealthPortNegotiation.describeRaw(rawHealthPort) + " using=" + peerHealthPort);
                        }
                        Log.i(TAG, "exchange recv: myVirtualIp=" + assignedIp + " peerVirtualIp=" + peerIp
                                + " exposedLan=" + exposedLan);
                        DiagLog.i(TAG, "exchange recv myIp=" + assignedIp + " peerIp=" + peerIp + " exposedLan=" + exposedLan);

                        // gonc StartUdpTunnel
                        emitProgress(expectedGeneration, TunnelState.PUNCHING,
                                "正在进行 P2P 打洞" + attemptSuffix, "", "", "");
                        JSONObject tunnelReq = new JSONObject();
                        tunnelReq.put("token", punchToken);
                        tunnelReq.put("role_hint", "active");
                        tunnelReq.put("traversal_mode", "auto");
                        tunnelReq.put("network", "udp4");
                        tunnelReq.put("timeout_secs", UDP_TUNNEL_TIMEOUT_SEC);
                        tunnelReq.put("local_listen_ip", "127.0.0.1");
                        tunnelReq.put("local_listen_port", 0);
                        tunnelReq.put("remote_target_ip", "127.0.0.1");
                        tunnelReq.put("remote_target_port", WG_LISTEN_PORT);
                        tunnelReq.put("allow_relay", false);

                        TunnelResult tunnelResult = traversal.start(tunnelReq);
                        DiagLog.i(TAG, "tunnel ok=" + tunnelResult.getOK()
                                + " traversal=" + tunnelResult.getSelectedTraversal()
                                + " transport=" + tunnelResult.getTransportMode()
                                + " peerEndpoint=" + tunnelResult.getPeerEndpoint()
                                + " nat=" + tunnelResult.getLocalNATType() + "/" + tunnelResult.getRemoteNATType()
                                + " error=" + tunnelResult.getError());
                        if (!tunnelResult.getOK()) {
                            throw new AppException(tunnelResult.getErrorCode(), tunnelResult.getError());
                        }
                        goncHandleId = tunnelResult.getHandleID();
                        selectedNetwork = tunnelResult.getNetwork();
                        ensureStartGeneration(expectedGeneration);
                        int localForwardPort = (int) tunnelResult.getLocalForwardPort();
                        if (localForwardPort <= 0) {
                            throw new AppException(ErrorCodes.NativeDecodeInvalidPayload, "gonc 未返回有效本地转发端口");
                        }
                        Log.i(TAG, "gonc traversal selected=" + tunnelResult.getSelectedTraversal()
                                + " transport=" + tunnelResult.getTransportMode()
                                + " peerEndpoint=" + tunnelResult.getPeerEndpoint());
                        DiagLog.i(TAG, "traversal selected=" + tunnelResult.getSelectedTraversal());

                        // VpnService establish TUN fd
                        emitProgress(expectedGeneration, TunnelState.CONNECTING,
                                "正在建立虚拟网卡" + attemptSuffix, myVirtualIp, peerVirtualIp, exposedLan);
                        Builder builder = new Builder();
                        builder.setSession("p2pRemote");
                        builder.setMtu(WGVPN_MTU);
                        Network underlyingNetwork = currentUnderlyingNetwork();
                        if (underlyingNetwork != null) {
                            builder.setUnderlyingNetworks(new Network[]{underlyingNetwork});
                        }
                        // 注意：此处用 /32 声明本机虚拟 IP，与桌面 wg0.conf 的 /24 不同。
                        // VpnService 的路由完全由 addRoute 决定，/32 更精确，不会把整个
                        // 100.99.71.0/24 都拉进 TUN（避免影响本机其他同网段连接）。
                        builder.addAddress(myVirtualIp, 32);
                        // 路由对端虚拟 IP
                        builder.addRoute(peerVirtualIp, 32);
                        // 路由对端暴露的 LAN 网段
                        int routeAddedCount = 0;
                        if (!exposedLan.isEmpty()) {
                            for (String cidr : exposedLan.split(",")) {
                                String[] parts = cidr.trim().split("/");
                                if (parts.length == 2) {
                                    String routeIp = parts[0].trim();
                                    int routePrefix;
                                    try {
                                        routePrefix = Integer.parseInt(parts[1].trim());
                                    } catch (NumberFormatException nfe) {
                                        Log.w(TAG, "addRoute 跳过: 非法掩码 cidr=" + cidr);
                                        continue;
                                    }
                                    builder.addRoute(routeIp, routePrefix);
                                    routeAddedCount++;
                                    Log.i(TAG, "addRoute OK: " + routeIp + "/" + routePrefix);
                                } else {
                                    Log.w(TAG, "addRoute 跳过: 缺少掩码 cidr=" + cidr);
                                }
                            }
                        }
                        Log.i(TAG, "addRoute 汇总: 对端虚拟IP/32 + LAN网段共 " + routeAddedCount + " 条 LAN 路由");
                        // 已知限制：未配置 addDnsServer()。RDP/VNC 按虚拟 IP 直连不受影响；
                        // 若后续要解析对端 LAN 内域名，需要额外注入 DNS。
                        ParcelFileDescriptor establishedTun = builder.establish();
                        if (establishedTun == null) {
                            throw new AppException(ErrorCodes.WireguardConfigureBackendUnavailable, "VpnService 建立虚拟网卡失败");
                        }

                        // userspace WG Start + AddPeer
                        // TUN fd 所有权契约（评审 C3 + round 2 阻塞 1/建议 7，对齐
                        // libwgmobile WgStartWithBorrowedTunFd）：Go 侧复制原 fd 并独占
                        // 副本的全部路径关闭责任；Java 侧把原 fd 生命周期收敛到局部
                        // PFD——TunFdHandoff 保证 wgStart 调用结束后（成功、失败或抛
                        // 异常）恰一次关闭，不再以 wgRunning 状态反推 fd 归属。
                        final String wgPrivateKeyHex = privateKeyHex;
                        WgResult wgStart = TunFdHandoff.start(
                                establishedTun::getFd,
                                fd -> Libwgmobile.wgStartWithBorrowedTunFd(fd, wgPrivateKeyHex, WG_LISTEN_PORT, WGVPN_MTU),
                                () -> closeOriginalTunFdQuietly(establishedTun));
                        if (!wgStart.getOK()) {
                            throw new AppException(ErrorCodes.WireguardConfigureFailed, "WireGuard 启动失败：" + wgStart.getError());
                        }
                        wgRunning = true;
                        ensureStartGeneration(expectedGeneration);

                        String endpoint = "127.0.0.1:" + localForwardPort;
                        String allowedIps = peerVirtualIp + "/32";
                        if (!exposedLan.isEmpty()) {
                            allowedIps = allowedIps + "," + exposedLan;
                        }
                        Log.i(TAG, "wgAddPeer: endpoint=" + endpoint + " allowedIps=" + allowedIps
                                + " peerPubkey=" + peerPubkeyHex.substring(0, Math.min(16, peerPubkeyHex.length())) + "...");
                        DiagLog.i(TAG, "wgAddPeer endpoint=" + endpoint + " allowedIps=" + allowedIps);
                        WgResult wgPeer = Libwgmobile.wgAddPeer(peerPubkeyHex, endpoint, allowedIps, PERSISTENT_KEEPALIVE);
                        ensureStartGeneration(expectedGeneration);
                        if (!wgPeer.getOK()) {
                            throw new AppException(ErrorCodes.WireguardConfigureFailed, "WireGuard 添加 peer 失败：" + wgPeer.getError());
                        }

                        // 等 WG 握手（最多 30 秒，对齐桌面端 WIREGUARD_HANDSHAKE_TIMEOUT）
                        emitProgress(expectedGeneration, TunnelState.CONNECTING,
                                "等待安全通道握手" + attemptSuffix, myVirtualIp, peerVirtualIp, exposedLan);
                        long deadline = SystemClock.elapsedRealtime() + WG_HANDSHAKE_TIMEOUT_SEC * 1000L;
                        boolean handshakeOk = false;
                        while (SystemClock.elapsedRealtime() < deadline) {
                            ensureStartGeneration(expectedGeneration);
                            long hs = Libwgmobile.wgPeerLastHandshake(peerPubkeyHex);
                            if (hs > 0) {
                                handshakeOk = true;
                                break;
                            }
                            Thread.sleep(500);
                        }
                        if (!handshakeOk) {
                            throw new AppException(ErrorCodes.WireguardHandshakeTimeout,
                                    "WireGuard 握手超时（" + WG_HANDSHAKE_TIMEOUT_SEC + " 秒）");
                        }
                        ensureStartGeneration(expectedGeneration);

                        // 被动端跨账号时，WG 已完成握手但 AllowedIPs 仍为空；等待明确允许后才
                        // 把主动端状态报告为 CONNECTED。审批等待不触碰数据包热路径。
                        if (approvalRequired.get()) {
                            emitProgress(expectedGeneration, TunnelState.WAITING_APPROVAL,
                                    "连接请求已发送，请等待对方同意", myVirtualIp, peerVirtualIp, exposedLan);
                            if (!approvalDecisionLatch.await(65, TimeUnit.SECONDS)) {
                                throw new AppException(ErrorCodes.ConnectionApprovalTimeout, "被动端审批超时");
                            }
                            if (!"approval_granted".equals(approvalResult.get())) {
                                throw new AppException(ErrorCodes.ConnectionApprovalDenied,
                                        "被动端未允许业务数据：" + approvalResult.get());
                            }
                        }
                        ws.setPeerNotifyListener(null);

                        if (!traversal.localNatType().isEmpty()) lastLocalNat = traversal.localNatType();
                        if (!traversal.remoteNatType().isEmpty()) lastRemoteNat = traversal.remoteNatType();
                        if (!traversal.traversalPlan().isEmpty()) lastTraversalPlan = traversal.traversalPlan();
                        if (!traversal.traversalSelection().isEmpty()) lastTraversalSelection = traversal.traversalSelection();
                        if (!traversal.selectedNetwork().isEmpty()) lastSelectedNetwork = traversal.selectedNetwork();
                        for (String net : traversal.attemptedNetworks()) {
                            if (!allAttemptedNetworks.contains(net)) allAttemptedNetworks.add(net);
                        }
                        connectedTunnelResult = tunnelResult;
                        break;
                    } catch (Exception attemptError) {
                        if (traversal != null) {
                            if (!traversal.localNatType().isEmpty()) lastLocalNat = traversal.localNatType();
                            if (!traversal.remoteNatType().isEmpty()) lastRemoteNat = traversal.remoteNatType();
                            if (!traversal.traversalPlan().isEmpty()) lastTraversalPlan = traversal.traversalPlan();
                            if (!traversal.traversalSelection().isEmpty()) lastTraversalSelection = traversal.traversalSelection();
                            if (!traversal.selectedNetwork().isEmpty()) lastSelectedNetwork = traversal.selectedNetwork();
                            for (String net : traversal.attemptedNetworks()) {
                                if (!allAttemptedNetworks.contains(net)) allAttemptedNetworks.add(net);
                            }
                        }
                        boolean supersededInAttempt = attemptError instanceof RecoverySupersededException
                                || manualStopRequested
                                || networkRecovery.generation() != expectedGeneration;
                        if (supersededInAttempt) {
                            throw attemptError;
                        }
                        String attemptErrorCode = AppException.from(attemptError).errorCode;
                        boolean canRetry = !automaticRecovery
                                && attempt < maxAttempts
                                && TunnelAttemptRetryPolicy.shouldRetryAttempt(attemptErrorCode);
                        if (!canRetry) {
                            throw attemptError;
                        }
                        // 本轮失败但允许跨 attempt 重试：先通知对端取消旧 attempt 并彻底清理本轮资源。
                        if (attemptStarted && !peerReportedFailure && activeAttemptId != null) {
                            sendAttemptCancel(ws, opened, targetDeviceId, activeAttemptId, attemptErrorCode);
                        }
                        attemptStarted = false;
                        activeAttemptId = null;
                        ws.setPeerNotifyListener(null);
                        if (traversal != null) {
                            traversal.close();
                            if (activeTraversal == traversal) activeTraversal = null;
                            traversal = null;
                        }
                        cleanupNative();
                        myVirtualIp = "";
                        peerVirtualIp = "";
                        exposedLan = "";
                        selectedNetwork = "";

                        long retryDelayMs = TunnelAttemptRetryPolicy.backoffMs(attempt);
                        Log.w(TAG, "tunnel attempt " + attempt + "/" + maxAttempts
                                + " failed (" + attemptErrorCode + "), retrying in " + retryDelayMs
                                + "ms: " + safeErrorMessage(attemptError));
                        DiagLog.i(TAG, "attempt " + attempt + "/" + maxAttempts
                                + " failed code=" + attemptErrorCode + " retryInMs=" + retryDelayMs
                                + " msg=" + safeErrorMessage(attemptError));
                        emitProgress(expectedGeneration, TunnelState.PREPARING,
                                "第 " + attempt + "/" + maxAttempts + " 次连接失败，"
                                        + (retryDelayMs / 1000L) + " 秒后重试…", "", "", "");
                        sleepInterruptiblyForAttempt(retryDelayMs, expectedGeneration);
                    }
                }

                if (connectedTunnelResult == null) {
                    throw new AppException(ErrorCodes.TraversalExecutionExhausted, "多次尝试后仍未能建立隧道");
                }

                // 上报成功
                try {
                    apiClient.reportP2PEnd(
                            opened,
                            targetItem,
                            true,
                            connectedTunnelResult.getLocalNATType(),
                            connectedTunnelResult.getRemoteNATType(),
                            lastTraversalPlan,
                            lastTraversalSelection,
                            connectedTunnelResult.getNetwork(),
                            (android.os.SystemClock.elapsedRealtime() - startedAtMs) / 1000,
                            "",
                            ""
                    );
                } catch (Exception reportError) {
                    Log.w(TAG, "p2p/end 上报失败（不影响隧道）: " + reportError.getMessage());
                }

                // 评审 round 3 阻塞 1 / round 5 阻塞 2 / round 6 阻塞 2 / round 7 阻塞 1、2 /
                // round 8 阻塞 2：CONNECTED 成功提交——资格核对（手动停止标志/实时代次/
                // 尝试武装状态，纯类 TunnelConnectEligibility 判定）与唯一当前状态快照更新 +
                // 按提交序号入队有序派发 + 不可变派发快照捕获，全部在 policy 监视器
                // （networkRecovery）**同一临界区**内原子完成。提交被拒（取消/销毁落地）→
                // 抛 RecoverySupersededException 走 superseded 清理：不发 CONNECTED、不拿
                // 唤醒锁、不启动流量轮询、不调 install。install(session) 锁内检查仍是
                // 会话安装的原子兜底。
                // 评审 round 8 阻塞 2c：connectedAtMs 作为候选载荷传入 commitConnected，
                // 仅当成功登记后才写入计时字段——被拒提交绝不污染 connectedAtMs。
                long candidateConnectedAtMs = System.currentTimeMillis();
                String connectedMessage =
                        "隧道已建立 · " + selectedNetwork.toUpperCase(java.util.Locale.ROOT);
                TunnelStateCommit.BroadcastPayload connectedPayload =
                        new TunnelStateCommit.BroadcastPayload(candidateConnectedAtMs, cumulativeRx,
                                cumulativeTx, healthController.latencyMs(), tcpRetryRecommended,
                                symmetricNatHelpRecommended, selectedNetwork);
                TunnelStateCommit.Commit connectedCommit = tunnelStateCommit.commitConnected(
                        () -> TunnelConnectEligibility.connectAllowed(
                                manualStopRequested, networkRecovery.generation(), expectedGeneration,
                                healthController.isAttemptActive(expectedGeneration)),
                        expectedGeneration, TunnelState.CONNECTED, connectedMessage,
                        myVirtualIp, peerVirtualIp, exposedLan,
                        connectedPayload, TunnelStateCommit.NotificationAction.UPDATE);
                scheduleStateCommitDrain();
                if (connectedCommit == null) {
                    throw new RecoverySupersededException();
                }
                // 评审 round 8 阻塞 2b：副作用（唤醒锁/流量轮询/健康会话）受有效代次/
                // 取消状态门控——提交虽已登记，但若取消/销毁已推进代次或解除武装/置手动
                // 停止（queued STOPPED 尚未提交），isCurrentCommit（round 8 阻塞 2a 含
                // 代次核验）/isAttemptActive/manualStopRequested 任一失效即拒绝启动副作用，
                // 走 superseded 清理；取消端（onDestroy 串行清理/stopTunnel）负责摘除其
                // 可能已取得的轮询与唤醒锁。
                if (!tunnelStateCommit.isCurrentCommit(connectedCommit)
                        || !healthController.isAttemptActive(expectedGeneration)
                        || manualStopRequested) {
                    throw new RecoverySupersededException();
                }
                // 评审 round 8 阻塞 2c：提交成功登记后计时字段才生效。
                connectedAtMs = candidateConnectedAtMs;
                Log.i(TAG, "tunnel CONNECTED: myIp=" + myVirtualIp + " peerIp=" + peerVirtualIp
                        + " health target=" + peerVirtualIp + ":" + peerHealthPort);
                DiagLog.i(TAG, "CONNECTED myIp=" + myVirtualIp + " peerIp=" + peerVirtualIp);
                networkRecovery.markConnected(expectedGeneration);
                automaticRecoveryInProgress = false;
                acquireTunnelWakeLock();
                startTrafficPolling();
                // 健康会话代次绑定本次建链的 expectedGeneration（评审 round 3 阻塞 1 /
                // round 7 阻塞 2）：资格核对与提交在 policy 监视器临界区内原子完成，
                // 且受「该次提交仍为当前有效提交」约束，与会话快照一致。
                startHealthClient(expectedGeneration);

            } catch (Exception e) {
                String msg = e.getMessage();
                if (msg == null || msg.isEmpty()) msg = "建立隧道失败";
                Log.e(TAG, "tunnel failed", e);
                DiagLog.e(TAG, "tunnel failed", e);
                String errorCode = AppException.from(e).errorCode;
                boolean superseded = e instanceof RecoverySupersededException
                        || manualStopRequested
                        || networkRecovery.generation() != expectedGeneration;
                if (superseded) {
                    if (attemptWs != null) {
                        attemptWs.setPeerNotifyListener(null);
                    }
                    cleanupNative();
                    scheduleSupersededAttemptCleanup(
                            opened, targetItem, attemptWs, activeAttemptId, attemptStarted,
                            !lastLocalNat.isEmpty() ? lastLocalNat : (traversal != null ? traversal.localNatType() : ""),
                            !lastRemoteNat.isEmpty() ? lastRemoteNat : (traversal != null ? traversal.remoteNatType() : ""),
                            !lastTraversalPlan.isEmpty() ? lastTraversalPlan : (traversal != null ? traversal.traversalPlan() : ""),
                            !lastTraversalSelection.isEmpty() ? lastTraversalSelection : (traversal != null ? traversal.traversalSelection() : ""),
                            !lastSelectedNetwork.isEmpty() ? lastSelectedNetwork : (traversal != null ? traversal.selectedNetwork() : ""),
                            (android.os.SystemClock.elapsedRealtime() - startedAtMs) / 1000,
                            manualStopRequested ? ErrorCodes.ConnectionExecutionUserCancelled : ErrorCodes.ConnectionExecutionNetworkChanged);
                    Log.i(TAG, "discarded superseded tunnel start: generation=" + expectedGeneration);
                    return;
                }
                // 最终失败时若被动端可能仍在等待本次 attempt，尽力发一次 attempt_cancel 释放对端槽位。
                if (opened != null && attemptWs != null && attemptStarted && !peerReportedFailure
                        && activeAttemptId != null && !activeAttemptId.isEmpty()) {
                    sendAttemptCancel(attemptWs, opened, targetDeviceId, activeAttemptId, errorCode);
                }
                String reportLocalNat = !lastLocalNat.isEmpty() ? lastLocalNat
                        : (traversal != null ? traversal.localNatType() : "");
                String reportRemoteNat = !lastRemoteNat.isEmpty() ? lastRemoteNat
                        : (traversal != null ? traversal.remoteNatType() : "");
                String reportPlan = !lastTraversalPlan.isEmpty() ? lastTraversalPlan
                        : (traversal != null ? traversal.traversalPlan() : "");
                String reportSelection = !lastTraversalSelection.isEmpty() ? lastTraversalSelection
                        : (traversal != null ? traversal.traversalSelection() : "");
                String reportNetwork = !lastSelectedNetwork.isEmpty() ? lastSelectedNetwork
                        : (traversal != null ? traversal.selectedNetwork() : "");
                // 失败上报（p2p/open 已成功拿到 connection_id 才有意义上报 end）
                if (opened != null) {
                    try {
                        apiClient.reportP2PEnd(opened, targetItem, false,
                                reportLocalNat,
                                reportRemoteNat,
                                reportPlan,
                                reportSelection,
                                reportNetwork,
                                (android.os.SystemClock.elapsedRealtime() - startedAtMs) / 1000,
                                errorCode, msg);
                    } catch (Exception reportError) {
                        Log.w(TAG, "p2p/end 失败上报异常: " + reportError.getMessage());
                    }
                }
                cleanupNative();
                if (automaticRecovery) {
                    handleAutomaticRecoveryFailure(owner, e);
                    return;
                }
                tcpRetryRecommended = TraversalPolicy.tcpRetryRecommended(
                        connectionPreferences.tcp, errorCode, allAttemptedNetworks);
                symmetricNatHelpRecommended = TraversalPolicy.symmetricNatHelpRecommended(
                        errorCode, reportLocalNat, reportRemoteNat);
                if (tcpRetryRecommended) msg += "\n已开启 TCP 优先，建议关闭后重试。";
                // 评审 round 7 阻塞 3 / round 9 阻塞 3a：FAILED 提交自带 NOTIFY_AND_DETACH
                // 动作——主线程有序 drain 更新通知内容并退下前台（通知保留，用户看到真实
                // 失败原因）；native 线程不再直接调用 stopForeground。提交经 emitGuarded
                // 守卫（核对 !manualStopRequested && !destroyed && 实时代次 ==
                // expectedGeneration && 唯一快照未处终态）——阻塞失败上报期间销毁/取消
                // 已先行登记 STOPPED 时拒绝，绝不在 STOPPED 后覆盖为 FAILED。
                boolean failedCommitted = emitGuarded(expectedGeneration,
                        () -> !manualStopRequested && !healthController.isDestroyed(),
                        TunnelState.FAILED, msg, "", "", "",
                        TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH);
                // 失败提交仍属于当前尝试时，才请求停止服务。
                if (failedCommitted) {
                    stopServiceForAttempt(owner);
                }
            } finally {
                if (traversal != null) traversal.close();
                if (activeTraversal == traversal) activeTraversal = null;
                if (!automaticRecovery) {
                    manualStartQueued.set(false);
                    if (pendingStopIntent != null) {
                        networkHandler.post(() -> {
                            if (pendingStopIntent != null) {
                                stopIfNoTunnelWork();
                            }
                        });
                    }
                }
                if (attemptWs != null) {
                    attemptWs.setPeerNotifyListener(null);
                }
                synchronized (networkRecovery) {
                    tunnelWorkerThread = null;
                }
                // 单线程 executor 会复用此线程；清掉取消留下的 interrupt 状态。
                Thread.interrupted();
            }
        });
    }

    private void ensureStartGeneration(long expectedGeneration)
            throws RecoverySupersededException {
        if (manualStopRequested || networkRecovery.generation() != expectedGeneration) {
            throw new RecoverySupersededException();
        }
    }

    // 评审 round 6 阻塞 2：原 ensureConnectEligibility（CONNECTED 发布资格显式核验）
    // 已吸收进 tunnelStateCommit.commitConnected 的提交临界区——资格核对与逻辑状态
    // 登记原子完成，核验与提交不再分离（判定逻辑仍在纯类 TunnelConnectEligibility）。

    /**
     * 迟到 generation 的远端清理不能阻塞单线程建链队列；独立执行 best-effort cancel/end。
     */
    private void scheduleSupersededAttemptCleanup(ApiClient.OpenResult opened, DeviceItem target,
                                                  WsConnection ws, String attemptId,
                                                  boolean attemptStarted,
                                                  String localNatType, String remoteNatType,
                                                  String traversalPlan, String traversalSelection,
                                                  String selectedNetwork, long durationSeconds,
                                                  String reasonCode) {
        if (opened == null) {
            return;
        }
        try {
            attemptCleanupExecutor.execute(() -> {
                if (attemptStarted && ws != null && attemptId != null && !attemptId.isEmpty()) {
                    sendAttemptCancel(ws, opened, target.id, attemptId, reasonCode);
                }
                try {
                    apiClient.reportP2PEnd(opened, target, false, localNatType, remoteNatType,
                            traversalPlan, traversalSelection, selectedNetwork, durationSeconds,
                            reasonCode, ErrorCodes.ConnectionExecutionUserCancelled.equals(reasonCode) ? "用户取消建链" : "网络变化，旧建链已取消");
                } catch (Exception e) {
                    Log.w(TAG, "superseded p2p/end cleanup failed: " + e.getMessage());
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "schedule superseded attempt cleanup failed: " + e.getMessage());
        }
    }

    /** 等待 WS 信令通道就绪（最多 15s），未连接时立即唤醒退避重连，支持取消/网络切换打断。 */
    private void waitForWsSignalReady(WsConnection ws, Session session,
                                      long expectedGeneration, String suffix) throws Exception {
        ensureStartGeneration(expectedGeneration);
        if (ws.isConnected()) {
            return;
        }
        emitProgress(expectedGeneration, TunnelState.PREPARING,
                "正在等待信令通道就绪" + suffix, "", "", "");
        DiagLog.i(TAG, "waiting for WebSocket signal ready (timeout=" + WS_SIGNAL_READY_TIMEOUT_MS + "ms)");
        boolean ready = ws.waitForSignalReady(session, WS_SIGNAL_READY_TIMEOUT_MS,
                () -> manualStopRequested || networkRecovery.generation() != expectedGeneration);
        ensureStartGeneration(expectedGeneration);
        if (!ready) {
            throw new AppException(ErrorCodes.SignalSendDisconnected, "WebSocket 未连接，无法发送打洞信令");
        }
    }

    /** 可被取消/网络切换立即打断的 attempt 退避等待。 */
    private void sleepInterruptiblyForAttempt(long delayMs, long expectedGeneration)
            throws RecoverySupersededException {
        long deadline = SystemClock.elapsedRealtime() + Math.max(0L, delayMs);
        while (SystemClock.elapsedRealtime() < deadline) {
            ensureStartGeneration(expectedGeneration);
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0L) {
                break;
            }
            try {
                Thread.sleep(Math.min(200L, remaining));
            } catch (InterruptedException e) {
                ensureStartGeneration(expectedGeneration);
                Thread.currentThread().interrupt();
                throw new RecoverySupersededException();
            }
        }
        ensureStartGeneration(expectedGeneration);
    }

    /**
     * 带重试的 p2p/open。
     *
     * 背景：服务端「设备列表在线判断」（Redis TTL 120s）与「p2p/open 在线判断」
     * （内存 Hub 实时 WS + 心跳确认）使用两套数据源，常出现列表显示在线、但
     * p2p/open 判定「设备不在线」(code=1054) 的竞态；此外移动弱网下偶发超时或 5xx。
     *
     * 缓解：对 1054、超时、网络瞬断及服务端临时不可用按 1.5s/3s/4.5s 退避重试，
     * 期间支持取消/网络切换立即打断；鉴权失败与明确业务拒绝直接抛出。
     */
    private ApiClient.OpenResult openP2PWithRetry(String clientJobId, DeviceItem target,
                                                  long expectedGeneration) throws Exception {
        // 退避间隔（毫秒）：首次失败后等待 1.5s 再重试，之后 3s、4.5s。
        final long[] backoffMs = {1500L, 3000L, 4500L};
        Exception lastError = null;
        for (int attempt = 0; attempt <= backoffMs.length; attempt++) {
            ensureStartGeneration(expectedGeneration);
            try {
                return apiClient.openP2P(clientJobId, target);
            } catch (Exception error) {
                lastError = error;
                if (!TunnelAttemptRetryPolicy.shouldRetryOpenP2P(error, CODE_DEVICE_OFFLINE)) {
                    throw error;
                }
                if (attempt >= backoffMs.length) {
                    break;
                }
                Log.w(TAG, "p2p/open 临时失败（" + safeErrorMessage(error) + "），"
                        + (attempt + 1) + "/" + backoffMs.length + " 次重试前先等待 "
                        + backoffMs[attempt] + "ms（期间确认本机 WS 在线）");
                sleepConfirmingWs(backoffMs[attempt], expectedGeneration);
            }
        }
        throw lastError;
    }

    /**
     * 退避睡眠 durationMs，期间每 200ms 检查取消状态和本机保活 WS。
     */
    private void sleepConfirmingWs(long durationMs, long expectedGeneration)
            throws RecoverySupersededException {
        WsConnection ws = WsConnection.get(this);
        boolean reportedDown = false;
        long deadline = SystemClock.elapsedRealtime() + durationMs;
        while (SystemClock.elapsedRealtime() < deadline) {
            ensureStartGeneration(expectedGeneration);
            if (!reportedDown && !ws.isConnected()) {
                Log.w(TAG, "退避期间本机 WS 未连接，等待 PresenceService 重连");
                reportedDown = true;
            }
            long remaining = deadline - SystemClock.elapsedRealtime();
            if (remaining <= 0L) {
                break;
            }
            try {
                Thread.sleep(Math.min(200L, remaining));
            } catch (InterruptedException e) {
                ensureStartGeneration(expectedGeneration);
                Thread.currentThread().interrupt();
                throw new RecoverySupersededException();
            }
        }
        ensureStartGeneration(expectedGeneration);
    }

    /**
     * 启动流量统计轮询。CONNECTED 后每 {@link #TRAFFIC_POLL_INTERVAL_MS} 采样一次
     * WG peer 的 rx/tx 字节，累加为累计值并广播给 UI。
     *
     * WireGuard rekey 会把 rx/tx 计数器清零：当采样值小于上次采样值时，说明发生了
     * rekey，此时把当前采样值作为新基准（不计入 delta），避免累计值倒退。
     */
    private void startTrafficPolling() {
        // 评审 round 9 阻塞 2：启动门控——非销毁且唯一快照仍为活动态（非终态）才允许
        // 启动轮询；取消/销毁/终态落地后旧建链线程迟到的启动被拒（与串行清理任务的
        // stopTrafficPolling 收口于同一 native 串行队列）。
        if (!trafficPollAllowed()) {
            Log.i(TAG, "traffic polling start skipped: destroyed or terminal");
            return;
        }
        trafficPolling = true;
        lastSampleRx = 0;
        lastSampleTx = 0;
        healthController.resetLatency();
        trafficHandler.postDelayed(trafficPollRunnable, TRAFFIC_POLL_INTERVAL_MS);
    }

    private void stopTrafficPolling() {
        trafficPolling = false;
        trafficHandler.removeCallbacks(trafficPollRunnable);
    }

    /**
     * 流量轮询门控（评审 round 9 阻塞 2）：服务实例未销毁且唯一当前状态快照仍为
     * 活动态（非终态）时才允许轮询。销毁/终态（STOPPED/FAILED）后不再启动或续跑
     * 轮询——旧建链线程迟到的 startTrafficPolling 与采样续跑均被此门控拒绝。
     */
    private boolean trafficPollAllowed() {
        return !healthController.isDestroyed() && !TunnelState.isTerminal(currentState());
    }

    private final Runnable trafficPollRunnable = new Runnable() {
        @Override
        public void run() {
            // 评审 round 9 阻塞 2：销毁/终态后不再续排采样（门控与启动/采样一致）。
            if (!trafficPolling || !wgRunning || peerPubkeyHex.isEmpty() || !trafficPollAllowed()) {
                return;
            }
            try {
                executor.execute(WgvpnService.this::sampleTrafficAndReschedule);
            } catch (RejectedExecutionException e) {
                Log.w(TAG, "traffic poll stopped because native executor is closed");
            }
        }
    };

    /** 查询统计也进入 native 串行队列，避免与 wgStop/wgRemovePeer 并发。 */
    private void sampleTrafficAndReschedule() {
        // 评审 round 9 阻塞 2：采样续跑门控——销毁/终态后不再采样或续排（与启动门控一致）。
        if (!trafficPolling || !wgRunning || peerPubkeyHex.isEmpty() || !trafficPollAllowed()) {
            return;
        }
        try {
            WgTransferStats stats = Libwgmobile.wgPeerTransferBytes(peerPubkeyHex);
            if (stats != null && stats.getOK()) {
                long rx = stats.getRxBytes();
                long tx = stats.getTxBytes();
                // rekey 检测：计数器回绕（当前 < 上次）说明 WG 刚 rekey 清零，
                // 把当前值作为新基准；否则累加 delta。
                if (rx >= lastSampleRx) {
                    cumulativeRx += rx - lastSampleRx;
                }
                if (tx >= lastSampleTx) {
                    cumulativeTx += tx - lastSampleTx;
                }
                lastSampleRx = rx;
                lastSampleTx = tx;
                // 流量刷新广播（评审 round 7 阻塞 2）：状态/载荷读取唯一当前状态快照
                // （绝不越过终态、绝不读被覆写的可变字段），计数/RTT 为本次周期刷新
                // 的对象、实时读取。
                broadcastTrafficRefresh();
            }
        } catch (Exception e) {
            Log.w(TAG, "traffic poll error: " + e.getMessage());
        }
        if (trafficPolling) {
            trafficHandler.postDelayed(trafficPollRunnable, TRAFFIC_POLL_INTERVAL_MS);
        }
    }

    /**
     * 启动隧道健康检查 TCP client（主动端角色）。
     *
     * 架构对齐桌面 p2p.rs active_health_session：
     * - 主动端（本机）作为 client 连接被动端 server「peer_virtual_ip:peerHealthPort」
     *   （协商值；对端未下发时回退 48082，见 HealthPortNegotiation）
     * - 连接成功后被动端 watchdog 取消首次连接超时判定（runtime.rs "connected" 事件）
     * - 每 5s 发 Ping / 收 Pong 维持长连接，让被动端持续判定隧道健康
     *
     * 为什么是 client 而非 server：Android VpnService TUN 入站 TCP 到不了本地 socket
     * （wireguard-go 解密后写 TUN fd，内核不路由到本地 ServerSocket）。出站方向（client
     * connect 到对端虚拟 IP）走 addRoute(peerVirtualIp) → wireguard-go 加密发出，正常工作。
     *
     * 心跳失败只重连，不主动断开隧道：Android 主动端的隧道活性由 WG WgPeerLastHandshake
     * 判断；本 client 的唯一目的是让被动端 watchdog 不误判超时。
     */
    private void startHealthClient(long expectedGeneration) {
        final long sourceDeviceId;
        try {
            sourceDeviceId = sessionStore.require().deviceId;
        } catch (Exception e) {
            Log.w(TAG, "health client skipped: no device id (" + e.getMessage() + ")");
            return;
        }
        if (peerVirtualIp == null || peerVirtualIp.isEmpty()) {
            Log.w(TAG, "health client skipped: no peer virtual ip");
            return;
        }
        // 会话级隔离（评审 round 2 建议 5 / round 3 阻塞 1）：代次取本次建链的
        // expectedGeneration（发布 CONNECTED 前已重新核对）、对端地址、健康端口全部
        // 快照入不可变会话；线程在 install 前绑定、随会话在控制器锁内原子安装——
        // 停止路径只中断绑定到本会话的线程，绝不误中断后继安装的新线程。C2：
        // healthPort 为协商值（对端未下发时回退 48082，见 HealthPortNegotiation）。
        HealthSessionController.Session session = new HealthSessionController.Session(
                expectedGeneration, sourceDeviceId, peerVirtualIp, peerHealthPort);
        Thread thread = new Thread(() -> healthClientLoop(session), "health-client");
        session.thread = thread;
        if (!healthController.install(session)) {
            // 评审 round 4 阻塞 3：拒绝原因含旧会话未停止/尝试未武装/代次不符/
            // 已取消或已销毁——一律意味着本次建链不应启动健康检查（线程不启动、
            // 槽位不占用）。
            Log.i(TAG, "health session install rejected (running, cancelled, destroyed, or generation mismatch); skip start (gen="
                    + expectedGeneration + ")");
            return;
        }
        thread.start();
    }

    /**
     * 健康心跳主循环：connect → Hello → HelloAck → 每 5s Ping/Pong。
     * 连接失败或心跳超时则等待后重连，直到本会话不再当前（评审 round 2 建议 5 /
     * round 3 阻塞 1：会话级隔离——线程只读会话快照的地址/端口/设备 ID；共享状态
     * 写入全部经过 HealthSessionController + 会话身份守卫，旧代次线程醒来后只
     * 清理自己的 socket 并立即退出，绝不混用新会话的 IP，绝不误清新会话的 socket
     * 或握手标记）。
     */
    private void healthClientLoop(HealthSessionController.Session session) {
        while (healthController.isCurrent(session)) {
            java.net.Socket socket = null;
            try {
                socket = new java.net.Socket();
                // 先发布再 connect：stopHealthClient 可经 beginStop 捕获关闭正在
                // connect 的 socket，使 connect 立即抛异常退出，旧线程不会占用
                // 槽位长达 10 秒。
                healthController.publishSocket(session, socket);
                if (!healthController.isCurrent(session)) {
                    closeQuietly(socket);
                    break;
                }
                healthController.markHandshakeDown(session);
                socket.connect(new java.net.InetSocketAddress(session.peerVirtualIp, session.healthPort),
                        HEALTH_CONNECT_TIMEOUT_SEC * 1000);
                socket.setSoTimeout(HEALTH_PONG_TIMEOUT_SEC * 1000);
                Log.i(TAG, "health client connected to " + session.peerVirtualIp + ":" + session.healthPort
                        + " (gen=" + session.generation + ")");

                java.io.DataInputStream in = new java.io.DataInputStream(
                        new java.io.BufferedInputStream(socket.getInputStream()));
                java.io.DataOutputStream out = new java.io.DataOutputStream(
                        new java.io.BufferedOutputStream(socket.getOutputStream()));

                // 1. Hello 握手（对齐桌面 p2p.rs:340；设备 ID 取自会话快照）
                String hello = "{\"t\":\"Hello\",\"c\":{\"source_device_id\":"
                        + session.sourceDeviceId + ",\"protocol_version\":"
                        + TUNNEL_CONTROL_PROTOCOL_VERSION + "}}";
                HealthFrameCodec.write(out, hello);
                byte[] ackBytes = HealthFrameCodec.read(in);
                JSONObject ack = new JSONObject(new String(ackBytes, java.nio.charset.StandardCharsets.UTF_8));
                if (!"HelloAck".equals(ack.optString("t", ""))) {
                    Log.w(TAG, "health unexpected hello ack: " + ack);
                    throw new java.io.IOException("健康通道握手响应无效：" + ack);
                }
                JSONObject ackC = ack.optJSONObject("c");
                // 兼容性握手：只要求对端明确 ok 且版本不低于下限；不设上限
                // （本端消息集为 v3 基线，向上兼容新增字段/消息；未知消息忽略）。
                if (ackC == null || !ackC.optBoolean("ok", false)) {
                    Log.w(TAG, "health hello ack rejected: " + ack);
                    throw new java.io.IOException("健康通道握手被拒：" + ack);
                }
                int remoteVersion = ackC.optInt("protocol_version", 0);
                if (remoteVersion > 0 && remoteVersion < TUNNEL_CONTROL_PROTOCOL_MIN_COMPAT) {
                    String tooOldReason = "对端客户端协议版本过旧（对端 v" + remoteVersion
                            + "，本端要求 ≥ v" + TUNNEL_CONTROL_PROTOCOL_MIN_COMPAT
                            + "），请升级对端客户端后重试";
                    healthController.recordFailReason(session, tooOldReason);
                    Log.w(TAG, "health hello ack protocol too old: " + ack);
                    throw new java.io.IOException(tooOldReason);
                }
                if (remoteVersion > TUNNEL_CONTROL_PROTOCOL_VERSION) {
                    Log.i(TAG, "health handshake ok with peer protocol v" + remoteVersion
                            + " (local v" + TUNNEL_CONTROL_PROTOCOL_VERSION + ", compatible)");
                }
                // RTT 重置、握手就绪、失败原因清空——同一临界区内原子完成且带身份
                // 校验（评审 round 3 阻塞 1）；本会话仍当前才刷新 UI。
                boolean handshakeCurrent = healthController.markHandshakeReady(session);
                Log.i(TAG, "health handshake ok, starting heartbeat (gen=" + session.generation + ")");
                if (handshakeCurrent) {
                    emitStatusOnly();
                }

                // 2. 心跳循环：每 5s 发 Ping，等 Pong（对齐桌面 p2p.rs:398-419）
                while (healthController.isCurrent(session) && !socket.isClosed()) {
                    // 会话绑定认领（评审 round 3 阻塞 1）：只认领绑定到本会话的请求
                    // ——旧会话不误认领、请求不流向错误会话；测速目标地址取会话快照。
                    SpeedTestRequest speedRequest =
                            (SpeedTestRequest) healthController.claimSpeedTest(session);
                    if (speedRequest != null) {
                        runSpeedTest(in, out, speedRequest, session);
                        continue;
                    }
                    long ts = System.currentTimeMillis();
                    long reportedRttMs = healthController.latencyMs();
                    String ping = "{\"t\":\"Ping\",\"c\":{\"ts\":" + ts
                            + (reportedRttMs >= 0
                            ? ",\"reported_rtt_ms\":" + reportedRttMs : "")
                            + "}}";
                    long startedNanos = SystemClock.elapsedRealtimeNanos();
                    HealthFrameCodec.write(out, ping);
                    Long remoteSpeedRequestId = null;
                    while (true) {
                        byte[] pongBytes = HealthFrameCodec.read(in);
                        JSONObject pong = new JSONObject(new String(
                                pongBytes, java.nio.charset.StandardCharsets.UTF_8));
                        String messageType = pong.optString("t", "");
                        if ("Stop".equals(messageType)) {
                            enqueueStopTunnel("对端已断开连接", session);
                            return;
                        }
                        if ("SpeedTestRequest".equals(messageType)) {
                            JSONObject requestContent = pong.optJSONObject("c");
                            long requestId = requestContent == null
                                    ? 0 : requestContent.optLong("request_id", 0);
                            if (requestId <= 0 || remoteSpeedRequestId != null
                                    || healthController.isSpeedTestRunning()) {
                                sendSpeedTestError(out, requestId, "测速正在进行");
                            } else {
                                // 请求可能先于本次 Pong 到达。先保存请求并继续读取 Pong，
                                // 避免随后测速读取到遗留的心跳响应而发生控制帧错位。
                                remoteSpeedRequestId = requestId;
                            }
                            continue;
                        }
                        JSONObject pongC = pong.optJSONObject("c");
                        if (!"Pong".equals(messageType)
                                || pongC == null || pongC.optLong("ts", 0) != ts) {
                            Log.w(TAG, "health unexpected pong: " + pong);
                            throw new java.io.IOException("健康检查响应无效：" + pong);
                        }
                        break;
                    }
                    long rawRttMs = Math.max(0L, Math.round(
                            (SystemClock.elapsedRealtimeNanos() - startedNanos) / 1_000_000.0));
                    // RTT/成功时间更新——同一临界区内写入且带身份校验（评审 round 3
                    // 阻塞 1）；仍当前且 RTT 有变化才刷新 UI。
                    if (healthController.recordPong(session, rawRttMs)) {
                        emitStatusOnly();
                    }
                    if (remoteSpeedRequestId != null) {
                        handleRemoteSpeedTest(in, out, remoteSpeedRequestId, session);
                    }
                    // 等待下一个心跳周期（5s），收到测速请求或停止信号时立即唤醒。
                    healthController.waitForNextHeartbeatOrSpeedTest(
                            session, HEALTH_PING_INTERVAL_SEC * 1000L);
                }
            } catch (Exception e) {
                if (healthController.isCurrent(session)) {
                    // 连接/心跳失败：记录原因，测速入口能在等待 60s 超时前给出具体解释。
                    // 旧会话不写共享失败原因（会话身份守卫）。
                    healthController.recordFailReason(session, "健康通道连接失败（将自动重试）：" + e.getMessage());
                    Log.w(TAG, "health client error (will reconnect): " + e.getMessage());
                }
            } finally {
                // 会话级隔离：仅当本会话仍当前才清理共享状态；旧会话只关闭
                // 自己的 socket，绝不动新会话的标记或连接槽位。
                healthController.markHandshakeDown(session);
                if (socket != null) {
                    closeQuietly(socket);
                }
                healthController.clearSocketIfOwn(socket);
            }
            if (!healthController.isCurrent(session)) {
                // 会话已被替换或停止：不记录健康会话结束、不等待重连，立即退出。
                break;
            }
            recordHealthSessionEnded(session);
            // 重连前等待（对齐桌面 wgvpn_health_monitor_loop 5s 退避）
            if (healthController.isCurrent(session)) {
                long deadline = System.currentTimeMillis() + HEALTH_RECONNECT_DELAY_SEC * 1000L;
                while (healthController.isCurrent(session) && System.currentTimeMillis() < deadline) {
                    try {
                        Thread.sleep(Math.min(500L, deadline - System.currentTimeMillis()));
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        }
        Log.i(TAG, "health client loop exited (gen=" + session.generation + ")");
    }

    // ---- 会话级隔离守卫（评审 round 2 建议 5 / round 3 阻塞 1）----
    // 全部会话身份守卫的读写已收敛进 HealthSessionController（单一内部锁、JVM
    // 单测直接覆盖交错用例）；本类不再持有健康会话共享状态字段与守护锁。

    private static void closeQuietly(java.net.Socket socket) {
        try {
            socket.close();
        } catch (Exception ignored) {
        }
    }

    private void recordHealthSessionEnded(HealthSessionController.Session session) {
        if (!healthController.isRunning() || !TunnelState.CONNECTED.equals(currentState())) {
            return;
        }
        long elapsedMs = healthController.elapsedSinceLastSuccessMs();
        if (elapsedMs < HEALTH_UNHEALTHY_TIMEOUT_MS) {
            return;
        }
        Log.w(TAG, "health unavailable for " + elapsedMs + "ms; submitting guarded stop task");
        StopClaimGate.Owner owner = activeAttempt;
        try {
            executor.execute(() -> {
                HealthSessionController.StopTargets targets = stopClaimGate.claimTimeoutStop(
                        owner, healthController, session, HEALTH_UNHEALTHY_TIMEOUT_MS, () -> {
                            manualStopRequested = true;
                            automaticRecoveryInProgress = false;
                            networkRecovery.cancel();
                        });
                if (targets == null) {
                    Log.i(TAG, "health timeout stop skipped: owner already stopping or session no longer eligible");
                    return;
                }
                try {
                    healthController.markCancelledForAttempt(owner.generation);
                    stopTrafficPolling();
                    shutdownCapturedHealthTargets(targets);
                    finishTunnelTeardown("隧道健康检查超时，已断开", owner);
                } finally {
                    stopClaimGate.release(owner);
                }
            });
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "health timeout stop ignored: native executor closed", e);
        }
    }

    /** 从 UI 收到测速请求后，交给 health 线程串行执行，避免并发读写控制连接。 */
    private void startSpeedTest() {
        // TCP connect 早于 HelloAck，必须确认握手完成；否则测速任务可能被投递给
        // 即将关闭的连接，并一直等到总超时。门禁读取全部来自会话快照（评审
        // round 3 阻塞 1）：测速目标地址取本会话的不可变 peerVirtualIp 快照，
        // 绝不读取可变字段。
        HealthSessionController.Session gated = healthController.currentSession();
        if (!TunnelState.CONNECTED.equals(currentState()) || gated == null
                || gated.peerVirtualIp == null || gated.peerVirtualIp.isEmpty()
                || healthController.currentSocket() == null || !healthController.isHandshakeReady()) {
            String failReason = healthController.failReason();
            String reason = failReason == null || failReason.isEmpty()
                    ? "隧道未连接或健康通道尚未就绪"
                    : failReason;
            broadcastSpeedResult(false, 0, 0, 0, reason);
            return;
        }
        // 评审 round 4 阻塞 1：测速门以会话身份令牌占用——tryBeginSpeedTest 在
        // 同一锁内校验「本会话仍当前且门空闲」并签发令牌；会话过期或门被占用
        // 返回 null，旧线程不能占用新会话的测速门。
        HealthSessionController.SpeedTestHandle handle = healthController.tryBeginSpeedTest(gated);
        if (handle == null) {
            broadcastSpeedResult(false, 0, 0, 0, "测速正在进行或健康会话已变化");
            return;
        }
        controlExecutor.execute(() -> {
            SpeedTestRequest request = new SpeedTestRequest();
            // 评审 round 4 阻塞 1：offer 在同一锁内校验「绑定会话仍当前」（预约与
            // 入队原子）；会话已过期立即拒绝——请求不入队、不占用 control executor
            // 一整个测速超时，直接置失败并释放门。
            if (!healthController.offerSpeedTest(request, gated)) {
                healthController.endSpeedTest(handle);
                broadcastSpeedResult(false, 0, 0, 0, "健康会话已变化，测速已取消");
                return;
            }
            try {
                if (!request.completed.await(SPEED_TEST_TOTAL_TIMEOUT_SEC, TimeUnit.SECONDS)) {
                    request.error = "等待测速任务超时";
                }
                if (!request.error.isEmpty()) {
                    broadcastSpeedResult(false, 0, 0, 0, request.error);
                    return;
                }
                JSONObject result = new JSONObject(request.resultJson);
                broadcastSpeedResult(true,
                        result.optDouble("latency_ms", 0),
                        result.optDouble("download_mbps", 0),
                        result.optDouble("upload_mbps", 0), "");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                broadcastSpeedResult(false, 0, 0, 0, "测速已取消");
            } catch (Exception e) {
                broadcastSpeedResult(false, 0, 0, 0, "测速结果解析失败：" + e.getMessage());
            } finally {
                healthController.clearSpeedTestIfSame(request);
                // 评审 round 4 阻塞 1：仅当身份令牌恰为当前持门者才释放门——旧任务
                // 结束不能提前释放新会话进行中的测速门。
                healthController.endSpeedTest(handle);
            }
        });
    }

    /** 桌面端同款流程：5 次 RTT → 上传、下载各自 SpeedStart/Ready + 单向 TCP 测速。 */
    private void runSpeedTest(java.io.DataInputStream in, java.io.DataOutputStream out,
                              SpeedTestRequest request, HealthSessionController.Session session) {
        try {
            // 测速目标地址取会话不可变快照（评审 round 3 阻塞 1）；48084 测速端口不变。
            request.resultJson = performSpeedTest(in, out, session).toString();
        } catch (Exception e) {
            request.error = e.getMessage() == null ? "测速失败" : e.getMessage();
        } finally {
            request.completed.countDown();
        }
    }

    /** 被动端下发请求后仍由本主动端作为 client 执行，并将主动端视角结果回传。 */
    private void handleRemoteSpeedTest(java.io.DataInputStream in, java.io.DataOutputStream out,
                                       long requestId, HealthSessionController.Session session) throws Exception {
        // 评审 round 4 阻塞 1：测速门以会话身份令牌占用——会话过期（被替换/停止）
        // 返回 null，旧线程不能占用新会话的测速门。
        HealthSessionController.SpeedTestHandle handle = healthController.tryBeginSpeedTest(session);
        if (handle == null) {
            sendSpeedTestError(out, requestId, "测速正在进行或健康会话已变化");
            return;
        }
        try {
            // 测速目标地址取会话不可变快照（评审 round 3 阻塞 1）；48084 测速端口不变。
            JSONObject content = performSpeedTest(in, out, session).put("request_id", requestId);
            HealthFrameCodec.write(out, new JSONObject()
                    .put("t", "SpeedTestResult")
                    .put("c", content)
                    .toString());
        } catch (Exception e) {
            sendSpeedTestError(out, requestId,
                    e.getMessage() == null ? "测速失败" : e.getMessage());
        } finally {
            // 评审 round 4 阻塞 1：仅当身份令牌匹配当前持门者才释放。
            healthController.endSpeedTest(handle);
        }
    }

    private JSONObject performSpeedTest(java.io.DataInputStream in,
                                        java.io.DataOutputStream out,
                                        HealthSessionController.Session session) throws Exception {
        long totalLatencyMs = 0;
        for (int i = 0; i < SPEED_TEST_PING_COUNT; i++) {
            // 桌面端 SpeedPing.nonce 按无符号 u64 反序列化，必须保证非负。
            long nonce = System.nanoTime() & Long.MAX_VALUE;
            long startedAt = System.nanoTime();
            HealthFrameCodec.write(out,
                    "{\"t\":\"SpeedPing\",\"c\":{\"nonce\":" + nonce + "}}");
            JSONObject pong = readSpeedControlMessage(in, out, session);
            JSONObject content = pong.optJSONObject("c");
            if (!"SpeedPong".equals(pong.optString("t", "")) || content == null
                    || content.optLong("nonce", Long.MIN_VALUE) != nonce) {
                throw new java.io.IOException("测速延迟响应无效：" + pong);
            }
            totalLatencyMs += TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        }
        double uploadMbps = runSpeedTestDirection(in, out, false, session);
        double downloadMbps = runSpeedTestDirection(in, out, true, session);
        return new JSONObject()
                .put("latency_ms", totalLatencyMs / (double) SPEED_TEST_PING_COUNT)
                .put("upload_mbps", uploadMbps)
                .put("download_mbps", downloadMbps);
    }

    /** 单方向测速前都重新启动一次对端 one-off riperf3 server，对齐桌面端。 */
    private double runSpeedTestDirection(java.io.DataInputStream in, java.io.DataOutputStream out,
                                         boolean reverse, HealthSessionController.Session session) throws Exception {
        HealthFrameCodec.write(out, "{\"t\":\"SpeedStart\"}");
        JSONObject ready = readSpeedControlMessage(in, out, session);
        if (!"SpeedReady".equals(ready.optString("t", ""))) {
            throw new java.io.IOException("对端未准备测速：" + ready);
        }
        // 目标地址来自会话不可变快照参数（评审 round 3 阻塞 1）；SPEED_TEST_PORT（48084）不变。
        JSONObject nativeResult = new JSONObject(Riperf3Native.runClient(
                session.peerVirtualIp, SPEED_TEST_PORT, SPEED_TEST_DURATION_SEC, reverse));
        double mbps = nativeResult.optDouble("mbps", -1);
        if (mbps < 0) throw new java.io.IOException("测速结果缺少吞吐数据");
        return mbps;
    }

    private JSONObject readSpeedControlMessage(java.io.DataInputStream in,
                                              java.io.DataOutputStream out,
                                              HealthSessionController.Session session) throws Exception {
        while (true) {
            JSONObject message = new JSONObject(new String(
                    HealthFrameCodec.read(in), java.nio.charset.StandardCharsets.UTF_8));
            if ("Stop".equals(message.optString("t"))) {
                enqueueStopTunnel("对端已断开连接", session);
                throw new java.io.IOException("对端已断开连接");
            }
            if (!"SpeedTestRequest".equals(message.optString("t", ""))) {
                return message;
            }
            JSONObject content = message.optJSONObject("c");
            long requestId = content == null ? 0 : content.optLong("request_id", 0);
            sendSpeedTestError(out, requestId, "测速正在进行");
        }
    }

    private static void sendSpeedTestError(java.io.DataOutputStream out, long requestId,
                                           String error) throws Exception {
        HealthFrameCodec.write(out, new JSONObject()
                .put("t", "SpeedTestError")
                .put("c", new JSONObject()
                        .put("request_id", requestId)
                        .put("message", error))
                .toString());
    }

    private void broadcastSpeedResult(boolean success, double latencyMs, double downloadMbps,
                                      double uploadMbps, String message) {
        Intent intent = new Intent(ACTION_SPEED_RESULT);
        intent.setPackage(getPackageName());
        intent.putExtra(EXTRA_SPEED_SUCCESS, success);
        intent.putExtra(EXTRA_SPEED_LATENCY_MS, latencyMs);
        intent.putExtra(EXTRA_SPEED_DOWNLOAD_MBPS, downloadMbps);
        intent.putExtra(EXTRA_SPEED_UPLOAD_MBPS, uploadMbps);
        intent.putExtra(EXTRA_MESSAGE, message);
        sendBroadcast(intent, InternalBroadcasts.PERMISSION);
    }

    /** 撤销健康会话并关闭旧连接，对端停止确认由 native 清理队列执行。 */
    private void stopHealthClient() {
        synchronized (pendingPeerStops) {
            shutdownCapturedHealthTargets(healthController.beginStop());
        }
    }

    /** 取消捕获到的测速请求和健康线程，保留该会话的对端停止参数。 */
    private void shutdownCapturedHealthTargets(HealthSessionController.StopTargets targets) {
        // 评审 round 4 阻塞 1：待认领测速请求随会话一并原子捕获并取消，锁外只唤醒
        // 捕获到的请求；旧 control 任务随后的 offer 由 offerSpeedTest 锁内校验，
        // 过期请求立即被拒绝（不再两步取走）。
        SpeedTestRequest pending = (SpeedTestRequest) targets.speedTestRequest;
        if (pending != null) {
            pending.error = "健康通道已断开，测速已取消";
            pending.completed.countDown();
        }
        if (targets.session != null && !targets.session.peerVirtualIp.isEmpty()) {
            pendingPeerStops.offer(targets.session);
        }
        java.net.Socket socket = targets.socket;
        if (socket != null && !socket.isClosed()) {
            try { socket.close(); } catch (Exception ignored) {}
        }
        // 唤醒可能正在 sleep 的心跳线程：只中断绑定到被捕获会话的线程——即使
        // 此后已安装新会话，也绝不误中断它的线程。
        Thread thread = targets.thread;
        if (thread != null) {
            thread.interrupt();
        }
        Log.i(TAG, "health client stopped");
    }

    /** 串行清理旧资源，仅为仍持有尝试的停止任务提交终态。 */
    private void finishTunnelTeardown(String message, StopClaimGate.Owner owner) {
        String cleanupError = cleanupNative();
        resetTunnelCounters();
        synchronized (networkRecovery) {
            if (owner != activeAttempt || healthController.isDestroyed()) {
                return;
            }
            if (cleanupError.isEmpty()) {
                emit(TunnelState.STOPPED, message, "", "", "",
                        TunnelStateCommit.NotificationAction.DISMISS_FOREGROUND);
            } else {
                emit(TunnelState.FAILED, "隧道清理失败：" + cleanupError, "", "", "",
                        TunnelStateCommit.NotificationAction.NOTIFY_AND_DETACH);
            }
        }
        if (!cleanupError.isEmpty()) {
            Log.e(TAG, "tunnel cleanup incomplete: " + cleanupError);
        }
        stopServiceForAttempt(owner);
    }

    private void stopServiceForAttempt(StopClaimGate.Owner owner) {
        networkHandler.post(() -> stopServiceOnMain(owner));
    }

    // 与 onStartCommand 在主线程串行。迟到的 QUERY 可用新投递的 startId 重试。
    private void stopServiceOnMain(StopClaimGate.Owner owner) {
        if (owner != activeAttempt) {
            if (pendingStopIntent == owner) {
                pendingStopIntent = null;
            }
            return;
        }
        boolean stopped = stopSelfResult(latestDeliveredStartId);
        Log.i(TAG, "stopSelfResult(" + latestDeliveredStartId + ") -> " + stopped);
        pendingStopIntent = stopped ? null : owner;
    }

    private void acquireTunnelWakeLock() {
        acquireTunnelWakeLock(0L);
    }

    private void acquireTunnelWakeLock(long timeoutMs) {
        if (tunnelWakeLock == null) {
            PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (powerManager == null) {
                Log.w(TAG, "PowerManager unavailable; tunnel cannot hold wake lock");
                return;
            }
            tunnelWakeLock = powerManager.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, getPackageName() + ":wgvpn-tunnel");
            tunnelWakeLock.setReferenceCounted(false);
        }
        if (timeoutMs <= 0 && tunnelWakeLock.isHeld() && tunnelWakeLockTimed) {
            tunnelWakeLock.release();
            tunnelWakeLockTimed = false;
        }
        if (!tunnelWakeLock.isHeld()) {
            if (timeoutMs > 0) {
                tunnelWakeLock.acquire(timeoutMs);
                tunnelWakeLockTimed = true;
            } else {
                tunnelWakeLock.acquire();
                tunnelWakeLockTimed = false;
            }
            Log.i(TAG, "tunnel wake lock acquired");
        }
    }

    private void releaseTunnelWakeLock() {
        if (tunnelWakeLock != null && tunnelWakeLock.isHeld()) {
            tunnelWakeLock.release();
            tunnelWakeLockTimed = false;
            Log.i(TAG, "tunnel wake lock released");
        }
    }

    /**
     * 主动端放弃本次 attempt 时，通过 WS 发 attempt_cancel 通知被动端停止等待。
     * 对齐桌面 P2PAttemptMessage::AttemptCancel。失败静默忽略（被动端有自身超时兜底）。
     */
    private void sendAttemptCancel(WsConnection ws, ApiClient.OpenResult opened,
                                   long targetDeviceId, String attemptId, String reason) {
        try {
            JSONObject cancelData = new JSONObject();
            cancelData.put("type", "attempt_cancel");
            cancelData.put("protocol_version", 1);
            cancelData.put("attempt_id", attemptId);
            cancelData.put("reason", reason);
            ws.sendNotifyWaitAck(opened.connectionId, targetDeviceId,
                    ApiClient.buildMessageId(), opened.accessGrant, cancelData.toString());
        } catch (Exception e) {
            Log.w(TAG, "sendAttemptCancel failed (best-effort): " + e.getMessage());
        }
    }

    private void stopTunnel(String message, StopClaimGate.Owner owner) {
        healthController.markCancelledForAttempt(owner.generation);
        stopTrafficPolling();
        stopHealthClient();
        finishTunnelTeardown(message, owner);
    }

    private void enqueueStopTunnel(String message) {
        enqueueStopTunnel(message, null);
    }

    private void enqueueStopTunnel(String message, HealthSessionController.Session expected) {
        try {
            Runnable cancelSignal = stopClaimGate.enqueueStop(
                    () -> expected == null || healthController.isCurrent(expected) ? activeAttempt : null, () -> {
                healthController.markCancelled();
                cancelRecoveryLocked();
                // 线程由串行队列复用，必须在它退出本次建链前中断。
                Thread worker = tunnelWorkerThread;
                if (worker != null) {
                    worker.interrupt();
                }
                TraversalClient traversal = activeTraversal;
                return traversal == null ? null : traversal::cancelSignal;
            }, owner -> stopTunnel(message, owner));
            if (cancelSignal != null) {
                cancelSignal.run();
            }
        } catch (RejectedExecutionException e) {
            Log.w(TAG, "stop ignored because native executor is closed", e);
        }
    }

    /**
     * 关闭原 TUN fd 并记录异常（评审 round 2 建议 7）。TunFdHandoff 保证本方法
     * 是 wgStart 调用结束后（成功、失败、抛异常）的唯一关闭出口；Go 侧
     * WgStartWithBorrowedTunFd 已复制该 fd 并只负责关闭副本。极端路径下关闭
     * 失败会如实记日志，fd 可能滞留到进程退出。
     */
    private static void closeOriginalTunFdQuietly(ParcelFileDescriptor descriptor) {
        try {
            descriptor.close();
        } catch (Exception e) {
            Log.w(TAG, "tunFd close error: " + e.getMessage());
        }
    }

    /**
     * 在工作队列确认对端停止后，依次清理 WG、gonc 和 TUN 资源。
     */
    private String cleanupNative() {
        stopHealthClient();
        HealthSessionController.Session stopped;
        while ((stopped = pendingPeerStops.poll()) != null) {
            try { TunnelStopClient.stop(stopped.sourceDeviceId, stopped.peerVirtualIp, stopped.healthPort); }
            catch (Exception error) { Log.w(TAG, "peer stop confirmation failed", error); }
        }
        StringBuilder errors = new StringBuilder();
        releaseTunnelWakeLock();
        // TUN fd 不再在这里处理（评审 round 2 建议 7）：原 fd 生命周期由建链
        // 流程的局部 PFD + TunFdHandoff 收敛（wgStart 调用结束后恰一次关闭），
        // 副本由 wgStop 关闭；清理只负责 WG peer、gonc tunnel 与 WG 实例。
        Exception peerRemovalError = null;
        // 移除 WG peer
        if (wgRunning && !peerPubkeyHex.isEmpty()) {
            try {
                Libwgmobile.wgRemovePeer(peerPubkeyHex);
                peerPubkeyHex = "";
            } catch (Exception e) {
                Log.w(TAG, "wgRemovePeer error: " + e.getMessage());
                // 后续 wgStop 成功会释放整个 WireGuard 实例，可覆盖单个 peer
                // 删除失败；只有 wgStop 也失败时才将其计为未完成清理。
                peerRemovalError = e;
            }
        }
        // 停止 gonc UDP tunnel
        if (!goncHandleId.isEmpty()) {
            try {
                PunchNative.stopUdpTunnel(goncHandleId);
                goncHandleId = "";
            } catch (Exception e) {
                Log.w(TAG, "stopUdpTunnel error: " + e.getMessage());
                appendCleanupError(errors, "停止 UDP tunnel", e);
            }
        }
        // 停止 userspace WG（副本由 wgStop 关闭）
        if (wgRunning) {
            try {
                Libwgmobile.wgStop();
                wgRunning = false;
                peerPubkeyHex = "";
            } catch (Exception e) {
                Log.w(TAG, "wgStop error: " + e.getMessage());
                if (peerRemovalError != null) {
                    appendCleanupError(errors, "移除 WireGuard peer", peerRemovalError);
                }
                appendCleanupError(errors, "停止 WireGuard", e);
            }
        }
        return errors.toString();
    }

    private static void appendCleanupError(StringBuilder errors, String operation, Exception error) {
        if (errors.length() > 0) errors.append("；");
        errors.append(operation).append("失败");
        String message = error.getMessage();
        if (message != null && !message.trim().isEmpty()) {
            errors.append("（").append(message.trim()).append("）");
        }
    }

    /**
     * 状态发射入口（评审 round 6 阻塞 2 / round 7 阻塞 1、2、3）：状态提交经协调器——
     * 资格核对（CONNECTED）、唯一当前状态快照更新、按提交序号入队与不可变派发
     * 快照捕获全部在 policy 监视器（networkRecovery）同一临界区内完成；真实广播/
     * 通知与前台通知动作由主线程单线程有序派发器（drainStateCommits）按提交顺序
     * 执行。可变字段覆写模式（applyCommittedState）已移除：状态读取一律经唯一
     * 当前状态快照（currentState()/currentCommit()）。
     */
    private void emit(String state, String message, String vIp, String peerIp, String lan) {
        emit(state, message, vIp, peerIp, lan, TunnelStateCommit.NotificationAction.UPDATE);
    }

    /**
     * 带通知动作的状态发射入口（评审 round 7 阻塞 3）：STOPPED 携带
     * DISMISS_FOREGROUND（随提交撤销前台通知）、FAILED 携带 NOTIFY_AND_DETACH
     * （更新通知并退下前台、通知保留），其余默认 UPDATE——通知动作全部在主线程
     * drain 中按提交顺序执行。
     */
    private void emit(String state, String message, String vIp, String peerIp, String lan,
                      TunnelStateCommit.NotificationAction notificationAction) {
        // 派发快照字段解析：非空参数取新值，"" 表示「该字段本阶段无新值，保持不变」
        // （历史语义保留——PUNCHING 等中间阶段 emit(...,"","","","") 绝不覆盖已解析
        // 的 LAN 网段）；快照捕获后不可变，drain 绝不混读可变字段。
        String resolvedVirtualIp = vIp != null && !vIp.isEmpty() ? vIp : myVirtualIp;
        String resolvedPeerIp = peerIp != null && !peerIp.isEmpty() ? peerIp : peerVirtualIp;
        String resolvedLan = lan != null && !lan.isEmpty() ? lan : exposedLan;
        tunnelStateCommit.commit(state, message, resolvedVirtualIp, resolvedPeerIp, resolvedLan,
                currentBroadcastPayload(), notificationAction);
        scheduleStateCommitDrain();
    }

    /**
     * 所属有效尝试的进度提交（评审 round 8 阻塞 3）：建链/恢复阶段的中间状态进度
     * 更新（PREPARING/EXCHANGING/PUNCHING/CONNECTING/WAITING_APPROVAL 等 UPDATE）经
     * TunnelStateCommit.commitForAttempt 在 policy 监视器同一临界区内核对「唯一快照
     * 未处终态 && 实时代次 == expectedGeneration && 未手动停止 && 尝试仍武装」，只有
     * 所属有效尝试才能提交；已失效尝试（取消/销毁/代次推进/终态已提交）的进度提交
     * 直接被拒、不改变快照、不入队 UPDATE 通知，绝不使快照从 STOPPED/FAILED 倒退。
     * attemptValid 核对零 I/O（手动停止标志 + 尝试武装状态），锁序 policy → controller
     * 单向无环。终态提交（STOPPED/FAILED）与恢复状态（DEGRADED）不走本入口——它们
     * 是系统级状态转换/终态，经 emit 无条件提交。
     */
    private void emitProgress(long expectedGeneration, String state, String message,
                              String vIp, String peerIp, String lan) {
        emitGuarded(expectedGeneration,
                () -> !manualStopRequested && healthController.isAttemptActive(expectedGeneration),
                state, message, vIp, peerIp, lan, TunnelStateCommit.NotificationAction.UPDATE);
    }

    /**
     * 受守卫的状态提交（评审 round 9 阻塞 3a）：经 TunnelStateCommit.commitForAttempt 在
     * policy 监视器同一临界区内核对「唯一快照未处终态 && 实时代次 == expectedGeneration
     * && validity」，全部成立才登记入队；失效（手动停止/销毁/代次推进/终态已提交）
     * 直接被拒、不改变快照、不入队通知。validity 为零 I/O 核对（手动停止标志/销毁/
     * 尝试武装状态），在 policy 监视器内调用，锁序 policy → controller 单向无环。
     * 用于恢复（DEGRADED）与失败（FAILED）提交——绝不在 STOPPED/取消/销毁后覆盖。
     */
    private boolean emitGuarded(long expectedGeneration, BooleanSupplier validity,
                                String state, String message, String vIp, String peerIp, String lan,
                                TunnelStateCommit.NotificationAction notificationAction) {
        String resolvedVirtualIp = vIp != null && !vIp.isEmpty() ? vIp : myVirtualIp;
        String resolvedPeerIp = peerIp != null && !peerIp.isEmpty() ? peerIp : peerVirtualIp;
        String resolvedLan = lan != null && !lan.isEmpty() ? lan : exposedLan;
        TunnelStateCommit.Commit commit = tunnelStateCommit.commitForAttempt(expectedGeneration,
                validity, state, message, resolvedVirtualIp, resolvedPeerIp, resolvedLan,
                currentBroadcastPayload(), notificationAction);
        scheduleStateCommitDrain();
        // 评审 round 10 阻塞 3a：返回提交结果——调用方据此决定后续动作（仅本次提交
        // 仍为当前所有者时才执行清理/停服务/排回调）。
        return commit != null;
    }

    /**
     * 唯一当前状态快照的 state（评审 round 7 阻塞 2）：所有守卫/读取点（ACTION_START
     * 防重、stopIfNoTunnelWork、onDestroy 终态判定、网络回调 tunnelActive 判定、
     * watchdog/测速门禁）一律读取它——不存在可变字段覆写模式，快照只按提交顺序
     * 前进。null（尚未提交）等价 IDLE。
     */
    private String currentState() {
        TunnelStateCommit.Commit current = tunnelStateCommit.currentCommit();
        return current != null ? current.state : TunnelState.IDLE;
    }

    /**
     * 不可变广播载荷捕获（评审 round 7 阻塞 2）：broadcastStatus 所需的全部字段在
     * 提交时刻捕获——计数/RTT 等可变字段绝不在派发时混读；emitStatusOnly 与流量
     * 刷新广播的计数/RTT 由调用方传实时值（刷新对象即计数本身）。
     */
    private TunnelStateCommit.BroadcastPayload currentBroadcastPayload() {
        return new TunnelStateCommit.BroadcastPayload(connectedAtMs, cumulativeRx, cumulativeTx,
                healthController.latencyMs(), tcpRetryRecommended, symmetricNatHelpRecommended,
                selectedNetwork);
    }

    /**
     * 调度有序派发（评审 round 6 阻塞 2 / round 7 阻塞 3）：drain 恒在主线程 Handler
     * 执行——单线程保证物理广播/通知动作顺序 = 提交顺序；服务实例销毁后 Handler
     * 消息仍执行，onDestroy/stopTunnel 的 STOPPED 广播与前景撤销可靠完成。drain
     * 幂等（队列空即 no-op），多次调度无害；单个 drain 会把调度时刻已入队的提交
     * 全部按序派发完。onDestroy/ACTION_START 亦可在主线程同步执行一次（保证退出/
     * 新前台生命周期开始前派发完毕）。
     */
    private void scheduleStateCommitDrain() {
        networkHandler.post(this::drainStateCommits);
    }

    /**
     * 单线程有序派发器 drain 动作（评审 round 6 阻塞 2 / round 7 阻塞 2、3）：恒在
     * 主线程执行——在提交锁外按提交顺序逐个取出提交，执行真实广播与提交自带的前台
     * 通知动作（UPDATE/DISMISS_FOREGROUND/NOTIFY_AND_DETACH）。广播载荷只读不可变
     * 快照；前台通知移除与派发通知同一条主线程串行路径——native 线程绝不调用
     * stopForeground，通知绝不在 STOPPED 后「复活」。
     */
    private void drainStateCommits() {
        drainStateCommits(null);
    }

    private void drainStateCommits(TunnelStateCommit.Commit through) {
        TunnelStateCommit.Commit commit;
        while ((commit = tunnelStateCommit.pollCommit()) != null) {
            DiagLog.i(TAG, "state=" + commit.state + " msg=" + commit.message);
            broadcastStatus(commit, commit.payload.rxBytes, commit.payload.txBytes,
                    commit.payload.latencyMs);
            switch (commit.notificationAction) {
                case UPDATE:
                    updateNotification(commit.state, commit.message, commit.peerIp);
                    break;
                case DISMISS_FOREGROUND:
                    // 随 STOPPED 撤销前台通知：净效果与既往「先通知、stopForeground(true)
                    // 移除」一致——STOPPED 通知绝不复活。
                    stopForeground(true);
                    break;
                case NOTIFY_AND_DETACH:
                    // 随 FAILED：更新通知内容并退下前台——通知保留，用户看到真实失败原因。
                    updateNotification(commit.state, commit.message, commit.peerIp);
                    stopForeground(false);
                    break;
                default:
                    break;
            }
            if (commit == through) {
                return;
            }
        }
    }

    /**
     * 流量刷新广播（评审 round 7 阻塞 2 / round 8 阻塞 2d）：统计刷新统一投递到主
     * 线程同一派发点——主线程实时读取当前唯一状态快照并发送，绝不跨线程持旧快照
     * 发送（避免后台线程拿快照后暂停、主线程先派发 STOPPED、恢复后仍发出旧
     * CONNECTED）。状态/message 与载荷字段读取唯一当前状态快照——绝不越过终态再发
     * 旧 CONNECTED、绝不读被覆写的可变字段；计数/RTT 为本次周期刷新的对象、实时读取。
     */
    private void broadcastTrafficRefresh() {
        networkHandler.post(this::broadcastTrafficRefreshOnMain);
    }

    /**
     * 主线程派发点（评审 round 9 阻塞 1）：先同步排空待派发队列（drainStateCommits），
     * 使已提交状态按提交顺序先发出，绝不绕过队列直发当前快照——杜绝「回放/统计请求
     * 先排队 → CONNECTED/STOPPED 随后登记且 drain 投其后 → 回放先读 STOPPED 广播、
     * 随后 drain 再发队列旧 CONNECTED/STOPPED」造成的 stopped → connected → stopped
     * 乱序。排空后再读唯一当前快照：统计刷新仅在仍为 CONNECTED（活动态）时发送，
     * 终态（STOPPED/FAILED）不再刷新流量。
     */
    private void broadcastTrafficRefreshOnMain() {
        drainStateCommits();
        // 评审 round 10 阻塞 2：只读主线程最后已派发快照（lastDispatchedCommit），绝不读
        // 「已登记未派发」的 currentCommit——空 drain 释放锁后 executor 登记 CONNECTED/
        // STOPPED 时，回放/统计不会抢先发出 STOPPED（下一次 drain 再按队序发旧状态）。
        TunnelStateCommit.Commit dispatched = tunnelStateCommit.lastDispatchedCommit();
        if (dispatched == null || !TunnelState.CONNECTED.equals(dispatched.state)) {
            return; // 尚未派发或已处终态：无流量可刷新。
        }
        broadcastStatus(dispatched, cumulativeRx, cumulativeTx, healthController.latencyMs());
    }

    /**
     * 仅用唯一当前状态快照向外回放一次，不改任何内部状态（评审 round 7 阻塞 2 /
     * round 8 阻塞 2d）：统一投递到主线程同一派发点——主线程实时读取当前唯一状态
     * 快照并发送，绝不跨线程持旧快照发送（避免后台线程拿快照后暂停、主线程先派发
     * STOPPED、恢复后仍发出旧 CONNECTED）。用于响应 ACTION_QUERY（Activity 配置变更
     * 后回查），避免 emit 改状态引发递归。绝不读可变字段——当前快照已处终态
     * （STOPPED/FAILED）时绝不越过终态再发旧 CONNECTED；计数/RTT 传实时值。
     */
    private void emitStatusOnly() {
        networkHandler.post(this::emitStatusOnlyOnMain);
    }

    /**
     * 主线程派发点（评审 round 9 阻塞 1）：先同步排空待派发队列（drainStateCommits），
     * 使已提交状态按提交顺序先发出，绝不绕过队列直发当前快照（杜绝 stopped →
     * connected → stopped 乱序）；排空后再实时读取唯一当前状态快照回放一次——读取的
     * 是排空后的最新快照，绝不越过待派发队列发出旧状态。
     */
    private void emitStatusOnlyOnMain() {
        drainStateCommits();
        // 评审 round 10 阻塞 2：只读主线程最后已派发快照（lastDispatchedCommit），绝不读
        // 「已登记未派发」的 currentCommit——杜绝空 drain 与读快照之间被 executor 插入
        // CONNECTED/STOPPED 而抢先发出 STOPPED 的 stopped → connected → stopped 乱序。
        TunnelStateCommit.Commit dispatched = tunnelStateCommit.lastDispatchedCommit();
        if (dispatched == null) {
            return; // 尚未派发：无状态可回放。
        }
        broadcastStatus(dispatched, cumulativeRx, cumulativeTx, healthController.latencyMs());
    }

    /**
     * 状态广播（评审 round 7 阻塞 2）：state/message/IP/LAN/载荷字段全部读取不可变
     * 提交快照——队列条目与直接回放绝不混读可变字段（旧条目绝不混入后续状态字段）。
     * 计数/RTT 由调用方传入：drain 传快照值；emitStatusOnly/流量刷新传实时值。
     */
    private void broadcastStatus(TunnelStateCommit.Commit commit, long rxBytes, long txBytes,
                                 long latencyMs) {
        Intent update = new Intent(ACTION_STATUS);
        update.setPackage(getPackageName());
        update.putExtra(EXTRA_STATE, commit.state);
        update.putExtra(EXTRA_MESSAGE, commit.message);
        update.putExtra(EXTRA_TCP_RETRY, commit.payload.tcpRetryRecommended);
        update.putExtra(EXTRA_SYMMETRIC_NAT_HELP, commit.payload.symmetricNatHelpRecommended);
        update.putExtra(EXTRA_NETWORK, commit.payload.selectedNetwork);
        update.putExtra(EXTRA_VIRTUAL_IP, commit.virtualIp);
        update.putExtra(EXTRA_PEER_VIRTUAL_IP, commit.peerIp);
        update.putExtra(EXTRA_EXPOSED_LAN, commit.lan);
        update.putExtra(EXTRA_CONNECTED_AT, commit.payload.connectedAtMs);
        update.putExtra(EXTRA_RX_BYTES, rxBytes);
        update.putExtra(EXTRA_TX_BYTES, txBytes);
        update.putExtra(EXTRA_LATENCY_MS, latencyMs);
        sendBroadcast(update, InternalBroadcasts.PERMISSION);
    }

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID, "p2pRemote wgvpn", NotificationManager.IMPORTANCE_LOW);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) {
            manager.createNotificationChannel(channel);
        }
    }

    private Notification notification(String title, String text) {
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        // contentIntent：点击通知跳转到 App 主界面（MainActivity）。
        // Android 12+ (API 31+) 要求 PendingIntent 必须指定 mutability 标志，这里用 IMMUTABLE。
        Intent openApp = getPackageManager().getLaunchIntentForPackage(getPackageName());
        openApp.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, openApp, pendingFlags);
        return builder
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title == null ? "p2pRemote" : title)
                .setContentText(text == null || text.isEmpty() ? "p2pRemote" : text)
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String state, String message, String peerIp) {
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager == null) return;
        String title;
        if (TunnelState.CONNECTED.equals(state)) {
            // 评审 round 7 阻塞 2：对端地址读取不可变提交快照（绝不读可变字段）。
            title = "隧道已建立 · " + peerIp;
        } else if (TunnelState.FAILED.equals(state)) {
            title = "隧道建立失败";
        } else if (TunnelState.STOPPED.equals(state)) {
            title = "p2pRemote 隧道";
        } else {
            title = "p2pRemote VPN";
        }
        manager.notify(NOTIFICATION_ID, notification(title, message));
    }

    /** 点分 IPv4 -> big-endian u32。 */
    private static long ipToU32(String ip) {
        String[] parts = ip.split("\\.");
        if (parts.length != 4) return 0;
        long result = 0;
        for (String p : parts) {
            result = (result << 8) | (Integer.parseInt(p) & 0xFF);
        }
        return result & 0xFFFFFFFFL;
    }

    /** big-endian u32 -> 点分 IPv4。 */
    private static String u32ToIp(long v) {
        return ((v >> 24) & 0xFF) + "." + ((v >> 16) & 0xFF) + "."
                + ((v >> 8) & 0xFF) + "." + (v & 0xFF);
    }

    /**
     * 根据 device_id 确定性计算虚拟 IP，对齐桌面端 passive_ip_for_device。
     * 算法：ip_start + (|device_id| % count)，count = ip_end - ip_start + 1。
     * 主动端用「目标设备 ID」计算被动端的期望 IP，作为 requested_ip 发送，
     * 让被动端采用同一 IP（被动端收到有效 requested_ip 会直接使用）。
     */
    private static long computePassiveIpForDevice(long deviceId, long ipStart, long ipEnd) {
        if (ipStart > ipEnd) return ipStart;
        // Math.abs(Long.MIN_VALUE) 仍为负，用位运算取绝对值避免
        long absId = (deviceId == Long.MIN_VALUE) ? Long.MAX_VALUE : Math.abs(deviceId);
        long count = ipEnd - ipStart + 1;
        if (count <= 0) return ipStart;
        return ipStart + (absId % count);
    }

    /**
     * hex 编码的 WG 公钥（64 字符）转 base64（44 字符），用于 ExchangePayload。
     * 桌面端期望 base64 格式的 pubkey。
     */
    private static String hexToBase64(String hex) {
        if (hex == null || hex.isEmpty()) return "";
        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < bytes.length; i++) {
            bytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP);
    }

    /**
     * base64 编码的 WG 公钥转 hex（64 字符），用于解析被动端回传的 ExchangePayload。
     * Android 的 userspace WG 需要 hex 格式。
     */
    private static String base64ToHex(String base64) {
        if (base64 == null || base64.isEmpty()) return "";
        byte[] bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT);
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b & 0xFF));
        }
        return sb.toString();
    }
}
