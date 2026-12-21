# 第三方声明 · 固件

`moss-firmware-1.0.8.13-r111.zip` 里的 `nuttx_ap.bin` 含有一个 **119,960 字节的 Glassly CFW 模块**
（身份串 `GLASSLYCFW-IO/111`）。该模块实现的是 Glassly 像素通道协议（`0xF0` 上的
`QUERY` / `IDENT` / `DIAG` / `PAGE_OPEN` / `RASTER` / `KEEPALIVE` / `GESTURE`），
其代码血缘是 [tetramo-labs/glassly-cfw](https://github.com/tetramo-labs/glassly-cfw)
的 `projects/rayneo-io/`，以 MIT 许可发布。

MIT 许可要求在「所有副本或实质性部分」中保留版权声明与许可全文，故在此附上。

## 上游许可

以下文本逐字取自上游仓库 `projects/rayneo-io/LICENSE`。

```
MIT License

Copyright (c) 2026 Tetramo, Inc.

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```

## 本项目做了什么

- **包内其余 23 个文件与原厂 1.0.8.13 逐字节一致**（已核对 MD5），版权归雷鸟创新所有，
  不适用任何开源许可。
- `OtaFileInfo.json` 在原厂清单基础上只改了 `nuttx_ap.bin` 的 `Size` 与 `Md5` 两项。
- **r111 模块本身的构建过程未在本仓库留档**：`lens-native` 的 `patches/` 只有 1.0.7.15 /
  1.0.7.22 的符号表，`patches/released/` 只到 r110，仓库里的
  `r111_ap_derived.json` 是从成品镜像**反推**出的 46 条字节差异（45 处 hook +
  1 处模块追加）。因此本仓库能证明「改了什么」，不能证明「怎么改出来的」。

## 与上游的关系

本项目**不是**上游 Glassly Flash Tool 的分支，也没有使用它的刷写工具。上游的
`GLASSLYCFW-IO/20`（2026-12-20 真机验证）基线是 1.0.4.12，与本包的 1.0.8.13
包结构不兼容；两者不能互刷，本项目也未验证过任何互刷路径。
