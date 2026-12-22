# R8/ProGuard 规则（release 开启 isMinifyEnabled + isShrinkResources）
#
# 本项目的特点：
# - 纯 Kotlin + Compose + Android 平台 API，未使用反射、序列化框架或动态类加载；
# - 协议编解码为手写 ByteBuffer 读写，无字段名反射依赖；
# - 四大组件（MainActivity / SyncService / MiniSyncApp）由 AAPT 生成的 keep 规则自动保留；
# - Compose / AndroidX / Kotlin 协程自带 consumer 规则，由 R8 自动合并。
#
# 因此无需额外 -keep 规则。如后续引入反射或序列化，请在此补充对应 keep 规则。
