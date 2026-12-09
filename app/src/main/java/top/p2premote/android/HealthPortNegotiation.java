package top.p2premote.android;

import org.json.JSONArray;
import org.json.JSONObject;

import java.math.BigInteger;

/**
 * C2：健康端口协商解析（纯逻辑类，不依赖 Android 框架，JVM 单测直接覆盖）。
 *
 * 协议依据（桌面 core/src/wgvpn_exchange.rs 的 ExchangePayload）：
 * health_port 为 u16 + #[serde(default)]——桌面端当前下发 41119
 * （health.rs HEALTH_PORT），旧版本不发该字段（反序列化结果为 0）。
 * 桌面端自己的消费规则（wgvpn_flow.rs peer_health_port）：advertised == 0
 * 时回退 LEGACY_HEALTH_PORT(48082)，否则原样使用。
 *
 * 严格类型校验（评审 round 2 建议 4，架构拍板：保留 Android 容错回退，
 * 严禁字符串/小数隐式强转）：
 * - 字段缺失（Java null）或整数 0：正常兼容回退旧端口；
 * - 整数类型（Integer/Long）且在 1..65535：原样使用；
 * - 其余类型（String "41119"、Double/Float 41119.9、Boolean、
 *   JSONObject/JSONArray、JSONObject.NULL、BigInteger 等）、负值、越界值：
 *   一律按非法处理——安全回退旧端口并标记 invalidAdvertised=true，由调用方
 *   打印 warning 日志；绝不拿非法端口去连接，也不让解析路径崩溃。
 *   桌面端的 u16 类型字段在解析阶段即拒绝任何非法值（整份载荷被拒），
 *   Android 侧选择记警告并回退，两端语义都记录在协议 README 中。
 */
final class HealthPortNegotiation {
    /** 旧健康端口：对齐桌面 health.rs LEGACY_HEALTH_PORT。对端未下发协商端口时的回退值。 */
    static final int LEGACY_HEALTH_PORT = 48082;
    /** TCP 端口合法下界：0 在协议里表示「未下发」，不是有效端口。 */
    private static final int MIN_PORT = 1;
    /** TCP 端口合法上界：桌面端字段类型为 u16。 */
    private static final int MAX_PORT = 65535;

    private HealthPortNegotiation() {
    }

    /** 解析结果：端口值 + 「非法值回退」标记（供调用方区分 warning 与常规 info 日志）。 */
    static final class Resolution {
        final int port;
        /** true：非法类型/非法值回退（需 warning 日志）；false：缺失/0 正常回退或正常采用。 */
        final boolean invalidAdvertised;

        Resolution(int port, boolean invalidAdvertised) {
            this.port = port;
            this.invalidAdvertised = invalidAdvertised;
        }
    }

    /**
     * 严格解析对端下发的 health_port 原始对象（JSONObject.opt("health_port") 的
     * 结果，不经任何隐式强转）。仅 Integer/Long 整数参与范围判断；其余类型与
     * 越界值一律安全回退旧端口。
     */
    static Resolution resolve(Object advertisedHealthPort) {
        if (advertisedHealthPort == null) {
            // 字段缺失：正常兼容回退，不标记非法。
            return new Resolution(LEGACY_HEALTH_PORT, false);
        }
        long port;
        if (advertisedHealthPort instanceof Integer) {
            port = ((Integer) advertisedHealthPort).longValue();
        } else if (advertisedHealthPort instanceof Long) {
            port = (Long) advertisedHealthPort;
        } else {
            // 非整数类型（String/Double/Float/Boolean/JSONObject/JSONArray/
            // JSONObject.NULL/BigInteger 等）：一律非法，严禁隐式强转；
            // 对端显式下发的 JSON null（JSONObject.NULL）同样落在此分支。
            return new Resolution(LEGACY_HEALTH_PORT, true);
        }
        if (port == 0) {
            // 整数 0：协议约定「未下发」（serde default），正常兼容回退。
            return new Resolution(LEGACY_HEALTH_PORT, false);
        }
        if (port < MIN_PORT || port > MAX_PORT) {
            // 负值/越界：只可能来自异常/恶意对端，按非法回退并标记。
            return new Resolution(LEGACY_HEALTH_PORT, true);
        }
        return new Resolution((int) port, false);
    }

    /**
     * health_port 原始对象的日志描述（评审 round 3 项 6）：仅输出类型名与标量
     * 值，绝不展开大型 JSONObject/JSONArray 容器——日志行长度与敏感面可控。
     * 缺失字段（Java null）标记为 &lt;missing&gt;；对端显式 JSON null
     * （JSONObject.NULL）标记为 null 值。
     */
    static String describeRaw(Object advertisedHealthPort) {
        if (advertisedHealthPort == null) {
            return "type=<missing>";
        }
        if (advertisedHealthPort == JSONObject.NULL) {
            return "type=JSONObject.NULL value=null";
        }
        if (advertisedHealthPort instanceof JSONObject || advertisedHealthPort instanceof JSONArray) {
            return "type=" + advertisedHealthPort.getClass().getSimpleName() + " value=<container>";
        }
        if (advertisedHealthPort instanceof Integer || advertisedHealthPort instanceof Long
                || advertisedHealthPort instanceof Boolean || advertisedHealthPort instanceof String
                || advertisedHealthPort instanceof Double || advertisedHealthPort instanceof Float
                || advertisedHealthPort instanceof BigInteger) {
            return "type=" + advertisedHealthPort.getClass().getSimpleName()
                    + " value=" + advertisedHealthPort;
        }
        return "type=" + advertisedHealthPort.getClass().getSimpleName() + " value=<unrecognized>";
    }
}