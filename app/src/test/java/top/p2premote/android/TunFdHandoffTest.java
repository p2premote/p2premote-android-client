package top.p2premote.android;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

/**
 * C3（评审 round 2 建议 7 + round 3 项 4）：TunFdHandoff 原 fd 交接边界的 JVM
 * 单测——成功、失败、异常、fd 取值异常与清理顺序全覆盖。
 *
 * 所有权契约：wgStart 调用结束后（无论结果）原 fd 恰关闭一次，然后返回结果或
 * 重抛异常；fd 值原样传递给 wgStart 调用；fd 取值（fdSupplier）也在受保护边界
 * 内——取值抛异常同样走关闭出口（作用域从取得 PFD 到尝试关闭原 fd 完全闭合）。
 */
public final class TunFdHandoffTest {

    @Test
    public void successfulStartReturnsResultAndClosesOriginalFdInOrder() {
        List<String> events = new ArrayList<>();
        String result = TunFdHandoff.start(
                () -> {
                    events.add("getFd");
                    return 42;
                },
                fd -> {
                    events.add("wgStart:" + fd);
                    return "ok";
                },
                () -> events.add("close"));
        assertEquals("ok", result);
        // 清理顺序：fd 取值与 wgStart 在前，close 只在调用完整返回后发生。
        assertEquals(List.of("getFd", "wgStart:42", "close"), events);
    }

    @Test
    public void failedStartResultIsReturnedAndOriginalFdClosedExactlyOnce() {
        List<String> events = new ArrayList<>();
        String result = TunFdHandoff.start(
                () -> 7,
                fd -> {
                    events.add("wgStart");
                    return "error";
                },
                () -> events.add("close"));
        // 失败结果原样返回（由调用方决定抛 AppException），原 fd 恰关闭一次。
        assertEquals("error", result);
        assertEquals(List.of("wgStart", "close"), events);
    }

    @Test
    public void thrownStartClosesOriginalFdAndPropagatesException() {
        List<String> events = new ArrayList<>();
        IllegalStateException boom = new IllegalStateException("native exploded");
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                TunFdHandoff.start(
                        () -> 9,
                        fd -> {
                            events.add("wgStart");
                            throw boom;
                        },
                        () -> events.add("close")));
        // 异常在关闭原 fd 后原样重抛（finally 保证关闭先于异常传播）。
        assertSame(boom, thrown);
        assertEquals(List.of("wgStart", "close"), events);
    }

    @Test
    public void throwingFdSupplierStillClosesOriginalFdAndPropagates() {
        List<String> events = new ArrayList<>();
        IllegalStateException boom = new IllegalStateException("pfd already closed");
        IllegalStateException thrown = assertThrows(IllegalStateException.class, () ->
                TunFdHandoff.start(
                        () -> {
                            events.add("getFd");
                            throw boom;
                        },
                        fd -> {
                            events.add("wgStart");
                            return "unreachable";
                        },
                        () -> events.add("close")));
        // fd 取值异常（评审 round 3 项 4）：wgStart 未执行，但关闭出口仍恰一次执行，
        // 异常原样重抛。
        assertSame(boom, thrown);
        assertEquals(List.of("getFd", "close"), events);
    }

    @Test
    public void nullResultStillClosesOriginalFd() {
        List<String> events = new ArrayList<>();
        assertNull(TunFdHandoff.start(() -> 3, fd -> null, () -> events.add("close")));
        assertEquals(List.of("close"), events);
    }
}