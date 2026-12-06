# Xposed 入口类只被 assets/xposed_init 按名引用，不在 Manifest
# 里，R8 默认可能改名/裁掉——整包保留本模块类，LSPosed 才能
# 按名加载入口，hook 侧的反射调用也依赖类/方法名稳定。
-keep class io.github.yuxiximyxx.xiaoxingauto.** { *; }
