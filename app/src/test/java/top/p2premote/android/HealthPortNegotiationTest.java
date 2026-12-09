package top.p2premote.android;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

import java.math.BigInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * C2 + 评审 round 2 建议 4：health_port 协商解析的严格类型校验。
 *
 * 直接覆盖原始 JSON / Object 输入（不经 optLong 隐式强转）：字段缺失、
 * JSONObject.NULL、0、"41119" 字符串、41119.9 小数、布尔、容器对象、
 * 负值、越界值、合法整数（Integer/Long）、边界值 1/65535，以及完整
 * JSONObject 载荷路径（opt("health_port") 原始对象直入 resolve）。
 */
public final class HealthPortNegotiationTest {

    @Test
    public void legacyPortConstantMatchesDesktop() {
        // 旧端口常量必须与桌面 health.rs LEGACY_HEALTH_PORT 一致。
        assertEquals(48082, HealthPortNegotiation.LEGACY_HEALTH_PORT);
    }

    @Test
    public void missingFieldIsNormalCompatFallback() {
        // JSONObject.opt 对缺失字段返回 Java null：正常兼容回退，不标记非法。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve(null);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, r.port);
        assertFalse(r.invalidAdvertised);
    }

    @Test
    public void zeroIsNormalCompatFallback() {
        // 旧版本不发该字段：serde default 0 → 正常兼容回退。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve(0);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, r.port);
        assertFalse(r.invalidAdvertised);
    }

    @Test
    public void negotiatedIntegerIsUsedAsIs() {
        // 桌面端当前下发的协商端口 41119（Integer）原样使用。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve(41119);
        assertEquals(41119, r.port);
        assertFalse(r.invalidAdvertised);
        // Long 类型（org.json 对大整数的产物）同样按整数处理。
        HealthPortNegotiation.Resolution lr = HealthPortNegotiation.resolve(41119L);
        assertEquals(41119, lr.port);
        assertFalse(lr.invalidAdvertised);
    }

    @Test
    public void boundaryPortsAreAccepted() {
        // TCP 端口合法边界：1 与 65535 原样使用、不标记非法。
        HealthPortNegotiation.Resolution low = HealthPortNegotiation.resolve(1);
        assertEquals(1, low.port);
        assertFalse(low.invalidAdvertised);
        HealthPortNegotiation.Resolution high = HealthPortNegotiation.resolve(65535);
        assertEquals(65535, high.port);
        assertFalse(high.invalidAdvertised);
    }

    @Test
    public void numericStringIsRejectedWithoutImplicitCoercion() {
        // "41119" 字符串：严禁隐式强转，按非法回退并标记。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve("41119");
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, r.port);
        assertTrue(r.invalidAdvertised);
    }

    @Test
    public void fractionalNumberIsRejected() {
        // 41119.9 小数：非整数类型，非法回退。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve(41119.9);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, r.port);
        assertTrue(r.invalidAdvertised);
    }

    @Test
    public void booleanContainersAndExplicitNullAreRejected() {
        // 布尔：非法回退。
        HealthPortNegotiation.Resolution bool = HealthPortNegotiation.resolve(Boolean.TRUE);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, bool.port);
        assertTrue(bool.invalidAdvertised);
        // JSONObject / JSONArray 容器：非法回退。
        assertTrue(HealthPortNegotiation.resolve(new JSONObject()).invalidAdvertised);
        assertTrue(HealthPortNegotiation.resolve(new JSONArray()).invalidAdvertised);
        // 对端显式下发的 JSON null（JSONObject.NULL）：非法回退。
        HealthPortNegotiation.Resolution nullObj = HealthPortNegotiation.resolve(JSONObject.NULL);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, nullObj.port);
        assertTrue(nullObj.invalidAdvertised);
        // 超出 Long 范围的 BigInteger：非 Integer/Long 整数，非法回退。
        assertTrue(HealthPortNegotiation.resolve(new BigInteger("99999999999999999999")).invalidAdvertised);
    }

    @Test
    public void negativeAndOutOfRangeIntegersAreRejected() {
        // 负值：非法回退。
        HealthPortNegotiation.Resolution neg = HealthPortNegotiation.resolve(-1);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, neg.port);
        assertTrue(neg.invalidAdvertised);
        assertTrue(HealthPortNegotiation.resolve(Long.MIN_VALUE).invalidAdvertised);
        // 越界正值：非法回退。
        HealthPortNegotiation.Resolution over = HealthPortNegotiation.resolve(65536);
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, over.port);
        assertTrue(over.invalidAdvertised);
        assertTrue(HealthPortNegotiation.resolve(Integer.MAX_VALUE).invalidAdvertised);
        assertTrue(HealthPortNegotiation.resolve(Long.MAX_VALUE).invalidAdvertised);
    }

    @Test
    public void legacyPortExplicitlyAdvertisedIsUsedAsIs() {
        // 对端显式下发旧端口（兼容监听模式）：原样使用、不标记非法。
        HealthPortNegotiation.Resolution r = HealthPortNegotiation.resolve(48082);
        assertEquals(48082, r.port);
        assertFalse(r.invalidAdvertised);
    }

    @Test
    public void payloadObjectRoundTrip() throws Exception {
        // 完整载荷路径：JSONObject.opt("health_port") 原始对象直入 resolve。
        JSONObject withPort = new JSONObject();
        withPort.put("health_port", 41119);
        assertEquals(41119, HealthPortNegotiation.resolve(withPort.opt("health_port")).port);

        // 缺失字段的载荷：opt 返回 Java null → 正常兼容回退。
        JSONObject missing = new JSONObject();
        assertNull(missing.opt("health_port"));
        HealthPortNegotiation.Resolution fallback = HealthPortNegotiation.resolve(missing.opt("health_port"));
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, fallback.port);
        assertFalse(fallback.invalidAdvertised);

        // 字符串端口的载荷：非法回退并标记（生产代码据此打 warning）。
        JSONObject stringPort = new JSONObject();
        stringPort.put("health_port", "41119");
        HealthPortNegotiation.Resolution stringResult = HealthPortNegotiation.resolve(stringPort.opt("health_port"));
        assertEquals(HealthPortNegotiation.LEGACY_HEALTH_PORT, stringResult.port);
        assertTrue(stringResult.invalidAdvertised);
    }

    @Test
    public void describeRawMarksMissingAndExplicitJsonNull() {
        // 缺失字段（Java null）：标记 <missing>，与「存在但非法」区分。
        assertEquals("type=<missing>", HealthPortNegotiation.describeRaw(null));
        // 对端显式 JSON null（JSONObject.NULL）：标记 null 值。
        assertEquals("type=JSONObject.NULL value=null",
                HealthPortNegotiation.describeRaw(JSONObject.NULL));
    }

    @Test
    public void describeRawNeverExpandsContainers() throws Exception {
        // 评审 round 3 项 6：大型容器仅记类型名，绝不展开内容（日志行长度与敏感面可控）。
        JSONObject big = new JSONObject();
        big.put("secret", "must-not-appear");
        big.put("nested", new JSONArray().put(1).put(2).put(3));
        String described = HealthPortNegotiation.describeRaw(big);
        assertEquals("type=JSONObject value=<container>", described);
        assertFalse(described.contains("must-not-appear"));
        String describedArray = HealthPortNegotiation.describeRaw(new JSONArray().put("x"));
        assertEquals("type=JSONArray value=<container>", describedArray);
        assertFalse(describedArray.contains("x"));
    }

    @Test
    public void describeRawShowsScalarValues() {
        // 标量类型：类型名与值如实记录（含非法标量——warning 日志需要给出对端原值）。
        assertEquals("type=Integer value=41119", HealthPortNegotiation.describeRaw(41119));
        assertEquals("type=Long value=41119", HealthPortNegotiation.describeRaw(41119L));
        assertEquals("type=String value=41119", HealthPortNegotiation.describeRaw("41119"));
        assertEquals("type=Double value=41119.9", HealthPortNegotiation.describeRaw(41119.9));
        assertEquals("type=Float value=1.5", HealthPortNegotiation.describeRaw(1.5f));
        assertEquals("type=Boolean value=true", HealthPortNegotiation.describeRaw(Boolean.TRUE));
        assertEquals("type=BigInteger value=99999999999999999999",
                HealthPortNegotiation.describeRaw(new BigInteger("99999999999999999999")));
    }

    @Test
    public void describeRawMarksUnrecognizedTypes() {
        // 白名单之外的类型：仅记类型名，不展开值。
        assertEquals("type=Object value=<unrecognized>",
                HealthPortNegotiation.describeRaw(new Object()));
    }
}