# XiaoxingAuto 小星自动记账

给小星记账（com.cxincx.xxjz）做自动记账的 LSPosed 模块，仿钱迹自动记账的形态。

- 抓账侧：在微信 / 支付宝进程里 hook 通知，识别付款/收款成功通知，解析金额与商户；
- 识别后弹确认窗（Miuix），选好分类/账户点「记账」才入账，不静默记账；
- 入账只走小星官方 URL Scheme 接口 `xxjz://api/create`（需在小星「设置 → 扩展功能」开启 URL Scheme），不 hook 小星本身（它有加固）；
- 记完账发一条「已记账 ¥X」高优先级通知，6 秒自动消失；
- 同一笔（同金额同商户）2 分钟内只弹一次；退款、红包不自动记。

作用域：微信（com.tencent.mm）、支付宝（com.eg.android.AlipayGphone）。
