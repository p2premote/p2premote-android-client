# iOS 构建依赖

`socket2/` 来自 crates.io 的 socket2 0.5.10，保留上游 MIT 和 Apache 2.0 许可证。`src/sys/unix.rs` 的 `set_tclass_v6` 平台声明包含 iOS，供 riperf3 设置 IPv6 流量类别。其余源码与发布版本一致。
