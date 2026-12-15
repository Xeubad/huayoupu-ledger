# 迁移测试夹具

`app/src/test/resources/migration-fixtures/` 下的账本、预期结果和 ZIP 由固定的合成数据生成。附件是 2×2 纯色 PNG。生成器只使用 Python 3.9+ 标准库，不读取旧备份、设备或个人数据。Gradle JVM 测试直接读取测试类路径中的资源。

```sh
python3 -B scripts/migration-fixtures/generate.py          # 重新生成
python3 -B scripts/migration-fixtures/generate.py --check  # 按字节复核
```
