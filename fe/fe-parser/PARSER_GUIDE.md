<!--
Copyright 2021-present StarRocks, Inc. All rights reserved.

Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
-->

# Parser 模块导读（PARSER_GUIDE.md）

版本说明：本文件为 `fe/fe-parser` 模块下用于了解 SQL 解析相关代码的入门与参考文档。

语言：中文。编码：UTF-8（无 BOM）。

简要任务接收与计划：
- 目标：整理 `fe-parser` 中与 SQL 解析有关的源码清单（尤其是 `com.starrocks.sql.parser` 包与 `com.starrocks.sql.ast` 子包），并对重点类逐一讲解其职责与用法，保存为本文件。
- 输出路径：`fe/fe-parser/PARSER_GUIDE.md`。

目录（快速导航）
- 概述
- `com.starrocks.sql.parser` 包文件清单与说明
- ANTLR 自动生成的相关文件（fe-grammar 位置）
- `com.starrocks.sql.ast` 子包概览（重要 AST 类一览）
- 逐文件/逐类详解（重点讲解）
- 推荐阅读顺序与调试/测试提示
- 参考与关联代码位置

===============================================================================

## 1. 概述

`fe-parser` 模块负责把 SQL 文本解析为 AST（抽象语法树），并提供与错误位置、错误信息本地化和基础解析数据结构相关的工具类。

主要职责：
- 提供解析期间的错误信息（本地化模板、格式化）
- 记录词法/语法元素在 SQL 文本中的位置信息（用于报错与日志）
- 定义大量 AST 节点（在 `com.starrocks.sql.ast` 包中）
- 与 ANTLR 生成的 Lexer/Parser/Visitor/Listener 协作（ANTLR 生成物位于 `fe-grammar/target/generated-sources/antlr4`）

注意：实际把 ANTLR 生成的 parse tree 转成 `com.starrocks.sql.ast` 中的 ParseNode 的逻辑通常位于 `fe-core`（例如 `AstBuilder`），也就是说解析入口、AST 构建的“桥接器”在 `fe-core`。因此学习顺序建议从本模块的工具类 -> ANTLR 生成器 -> `fe-core` 中的 `AstBuilder` 与 `StarRocksBaseVisitor` 子类着手。

===============================================================================

## 2. `com.starrocks.sql.parser` 包文件清单

在 `fe-parser/src/main/java/com/starrocks/sql/parser` 下当前主要源文件如下（按文件名排序）：

- `ErrorMsgProxy.java` —— 错误信息模板代理，用注解定义消息模版并在运行时按 args 格式化；提供 `ParserErrorMsg` 的代理实现。
- `ParserErrorMsg.java` —— 错误消息接口（带注解的模板定义），用于统一管理解析 / 分析阶段的错误模版。
- `ParsingException.java` —— 解析时抛出的运行时异常，封装了 detail 信息和 `NodePosition`，并重写 `getMessage()` 以包含位置信息。
- `NodePosition.java` —— 记录解析元素在 SQL 文本中的位置信息（start line/col 与 end line/col），由 ANTLR Token/TerminalNode 转换而来。

这些类构成了 parser 包的“基础设施” —— 错误消息模板、格式化代理、位置信息与解析异常。

-------------------------------------------------------------------------------

### 2.1 代码位置（项目相对路径）

- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ErrorMsgProxy.java`
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParserErrorMsg.java`
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParsingException.java`
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/NodePosition.java`

-------------------------------------------------------------------------------

## 3. ANTLR 生成文件（自动生成，位于 fe-grammar）

ANTLR 相关生成的类（通常不手动修改）位于：

- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksLexer.java`
- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksParser.java`
- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksBaseVisitor.java`
- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksVisitor.java`
- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksListener.java`
- `fe/fe-grammar/target/generated-sources/antlr4/StarRocksBaseListener.java`

说明：上述类的包声明也是 `package com.starrocks.sql.parser;`。在阅读解析流程时，必须同时查看这些生成文件的公有方法（例如规则对应的 enter/exit / visit 方法）以及将 parse tree 转换为 AST 的 Visitor（见下一节 `AstBuilder`）。

===============================================================================

## 4. `com.starrocks.sql.ast` 子包概览（在 fe-parser 内）

AST 节点大量定义在 `fe/fe-parser/src/main/java/com/starrocks/sql/ast` 下。该目录包含上百个 Java 文件，代表 FE 支持的 SQL 语法对应的 AST 节点。这里给出分层概览与若干重点类：

- 顶层节点：
    - `ParseNode.java`：所有解析节点的父接口/基类（或辅助类型）。
    - `TreeNode.java`：部分树结构通用类。
    - `StatementBase.java`：语句基类；所有具体 SQL 语句类（如 `CreateDbStmt`, `DropTableStmt`, `SelectStmt` 等）继承或变体基于它。
    - `OriginStatement.java`：源语句包装，保留原始 SQL 文本等。

- 重要工具类与访问器：
    - `AstVisitor.java`：用于遍历 AST 的 Visitor 模式基类，FE 的各类分析器/优化器会使用此 Visitor。

- 分类子目录（示例）：
    - `expression/`：表达式相关 AST 节点（函数、算术、比较等）
    - `group/`：与 group-by、聚合相关的节点
    - `spm/`, `translate/`, `txn/`, `integration/`, `feedback/` 等：分功能模块的节点

注：AST 文件非常多，建议按需阅读（先读 Statement/ParseNode/AstVisitor，再看与目标功能相关的语句类）。下面的“逐文件详解”部分将针对关键基础类与 parser 包相关类展开。

===============================================================================

## 5. 逐文件 / 逐类详解（重点讲解）

下面从 `com.starrocks.sql.parser` 包中的基础设施类开始，由浅入深逐一讲解；随后讲解与解析流程最密切相关的 AST 与 fe-core 中的桥接类（如 `AstBuilder`）。

### 5.1 ErrorMsgProxy.java

职责概述：
- 提供一个运行时的代理（Proxy），将带注解的接口方法（如 `ParserErrorMsg`）映射为字符串模板，并在调用时进行 MessageFormat 格式化。

关键点：
- 使用 Java 动态代理（Proxy.newProxyInstance）创建 `ParserErrorMsg` 的实例 `PARSER_ERROR_MSG`。
- 定义了注解 `@BaseMessage`，用于在接口方法上声明模板字符串。
- 内部缓存：对于没有参数的方法（args == null 或 length == 0）使用并发哈希表缓存格式化后的消息，以减少重复格式化开销。

重要段落（行为说明）：
- 当代理接收到方法调用：
    - 如果方法没有注解 `BaseMessage`，返回方法名（作为退路）
    - 否则将注解中的模板用 `MessageFormat` 格式化并返回结果

使用示例：
    - `ErrorMsgProxy.PARSER_ERROR_MSG.nodePositionPoint(12, 34)` -> 返回格式化后的 "at line 12, column 34"（或本地化内容）。

维护提示：
- 新增错误模版请在 `ParserErrorMsg` 中添加方法并使用 `@BaseMessage` 标注；不要修改代理逻辑。

源码参考路径：
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ErrorMsgProxy.java`

---

### 5.2 ParserErrorMsg.java

职责概述：
- 定义解析阶段与分析阶段的错误信息模版接口。通过 `ErrorMsgProxy` 在运行时得到格式化字符串实例。

关键点：
- 接口中的每个方法上使用 `@BaseMessage("...")` 注解声明模板。
- 模板使用 `MessageFormat` 风格（`{0}` `{1}` 等占位符），并注意单引号在模板中需成对出现（示例文件内已有几处双单引号书写）。

维护提示：
- 只修改或新增模板方法；真正的本地化（多语言）如果未来需要，可以把注解改成读取资源文件，但当前实现是把模板写在注解里。

源码参考路径：
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParserErrorMsg.java`

---

### 5.3 ParsingException.java

职责概述：
- 解析异常类型。封装 detailMsg 与 `NodePosition`，并重写 `getMessage()` 将位置与 detail 融合成可读错误信息。

关键点：
- `getMessage()` 会根据 `NodePosition` 是否为零（ZERO）决定是否输出位置信息，并借助 `ErrorMsgProxy.PARSER_ERROR_MSG.nodePositionPoint` / `nodePositionRange` 生成位置片段。
- 提供两个构造函数：
    - `ParsingException(String detailMsg, NodePosition pos)`：带位置信息
    - `ParsingException(String formatString, Object... args)`：兼容旧用法（无位置，使用 `NodePosition.ZERO`）

示例用法：
    throw new ParsingException("Unexpected token: '...'", new NodePosition(token));

源码参考路径：
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParsingException.java`

---

### 5.4 NodePosition.java

职责概述：
- 将 ANTLR 的 `Token` / `TerminalNode` 中的位置信息（line/charPositionInLine）封装为四元信息（startLine/startCol/endLine/endCol），用于错误定位和消息展示。

关键点：
- 提供若干构造函数，便于从 `TerminalNode` 或 `Token` 创建 `NodePosition`。
- 常量 `NodePosition.ZERO` 表示无位置信息（值为 0,0,0,0）。
- 提供 `isZero()` 判断位置信息是否存在。

源码参考路径：
- `fe/fe-parser/src/main/java/com/starrocks/sql/parser/NodePosition.java`

维护提示：
- 注意 `Token` 中 `getCharPositionInLine()` 返回的是列（从 0 开始），可根据需要在展示处 +1，但当前系统多处直接使用该值并与 ERR 模板配合展示。

===============================================================================

## 6. 与解析流程最相关的其他重要类（跨模块）

解析流程简述：
1. 输入 SQL 文本 -> 由 ANTLR 生成的 `StarRocksLexer` 分词 -> `StarRocksParser` 生成 parse tree。
2. 使用 `StarRocksBaseVisitor` 或 `StarRocksVisitor`（在 `fe-grammar` 生成）遍历 parse tree，将 parse tree 转换为 `com.starrocks.sql.ast` 包中的 `ParseNode` 子类。该步骤的具体实现位于 `fe-core`：`AstBuilder`（`com.starrocks.sql.parser.AstBuilder`）负责把 parse tree 转为 AST。
3. AST 交给 Analyzer（`fe-core`）进行语义分析。

下面列出与本模块强关联且建议阅读的类：

- `fe-core/src/main/java/com/starrocks/sql/parser/AstBuilder.java`（核心）
    - 说明：`AstBuilder` 继承自 ANTLR 的 `StarRocksBaseVisitor<ParseNode>`（即在 `fe-grammar/target/generated-sources/antlr4` 中生成的基类），负责把每个语法规则的 parse tree node 映射为 `ParseNode` / AST 节点。
    - 重点阅读位置：类头、构造器、visitXXX 方法（每个 visit 方法通常负责创建对应的 AST 节点）。

- ANTLR 生成的 Visitor / BaseVisitor
    - 路径：`fe/fe-grammar/target/generated-sources/antlr4/StarRocksBaseVisitor.java` 等
    - 说明：这些类定义了访问 parse tree 的接口/基类。`AstBuilder` 的方法签名与这些方法一一对应（例如 `visitSelectStatement`）。

===============================================================================

## 7. 推荐阅读顺序（快速上手）

1. `PARSER_GUIDE.md`（本文件，先通览）
2. `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParserErrorMsg.java`（看能报出哪些错误）
3. `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ErrorMsgProxy.java`（理解模板与动态代理）
4. `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParsingException.java` 与 `NodePosition.java`
5. `fe-grammar/StarRocks.g4`（阅读语法定义）
6. `fe-grammar/target/generated-sources/antlr4/StarRocksParser.java` / `StarRocksBaseVisitor.java`
7. `fe-core/src/main/java/com/starrocks/sql/parser/AstBuilder.java`（parse tree -> AST 的映射实现）
8. `fe/fe-parser/src/main/java/com/starrocks/sql/ast/StatementBase.java` 与若干具体语句类（如 `CreateDbStmt`、`SelectStmt`）

===============================================================================

## 8. 调试与测试提示

- 在修改 grammar（`.g4`）后，运行 `fe/fe-grammar` 的构建以重新生成 ANTLR 代码：

```pwsh
cd .\fe\fe-grammar
mvn generate-sources
``` 

- 如果只想快速编译 parser 相关模块：

```pwsh
cd .\fe
mvn -pl fe-parser,fe-grammar,fe-core package -DskipTests
``` 

- 查找 AST 构建问题时，在 `AstBuilder` 的对应 `visitXXX` 方法中打断点；错误信息会以 `ParsingException` 抛出，`getMessage()` 会包含 `NodePosition` 信息，便于定位原始 SQL 的行列。

===============================================================================

## 9. 参考文件与代码位置（快速索引）

- parser 包基础类：
    - `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ErrorMsgProxy.java`
    - `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParserErrorMsg.java`
    - `fe/fe-parser/src/main/java/com/starrocks/sql/parser/ParsingException.java`
    - `fe/fe-parser/src/main/java/com/starrocks/sql/parser/NodePosition.java`

- AST 源码目录（大量文件，请按需阅读）：
    - `fe/fe-parser/src/main/java/com/starrocks/sql/ast/` （含多个子目录）

- ANTLR 生成文件：
    - `fe/fe-grammar/target/generated-sources/antlr4/StarRocks*.java`

- parse tree -> AST 的桥接（核心实现，位于 fe-core）：
    - `fe/fe-core/src/main/java/com/starrocks/sql/parser/AstBuilder.java`

===============================================================================

## 10. 附：复用的快速检索命令（PowerShell）

在项目根目录下（Windows / pwsh）可以用下列命令列出 parser 包下的源文件：

```pwsh
Get-ChildItem -Path .\fe -Recurse -Include *.java | Select-String -Pattern "package com.starrocks.sql.parser" | Select-Object -Unique Path
``` 

列出 AST 目录下的文件：

```pwsh
Get-ChildItem -Path .\fe\fe-parser\src\main\java\com\starrocks\sql\ast -Recurse -File | Select-Object -ExpandProperty FullName
```

===============================================================================

如果你希望我把 `com.starrocks.sql.ast` 下每个 Java 文件都逐一列出并给出 1-2 行的用途说明（自动生成更详尽的表格），我可以继续扫描该目录并把完整列表追加到本文件末尾（注意：该列表会很长）。

下一步建议（可选）：
- 我可以生成一个更详细的 `PARSER_GUIDE_SOURCES.json`，包含发现的每个源文件路径、包名、首行类/接口声明、以及简单描述（按自动规则生成）。是否需要？

---

作者/维护：自动生成（由助手基于代码库分析生成）。

