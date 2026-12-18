# 档案元数据模板

- 模板管理：字段（文本/日期/枚举/数字、必填、默认值、枚举选项）增删改；内置「档案常用模板」（题名、档号、全宗号、目录号、案卷号、件号、责任者、成文日期、保管期限、密级、页数、备注），内置不可删，可复制修改。存数据目录 `metadata-templates.json`。
- 批量套用：选文档或文件夹 + 公共字段；档号提取模式如 `{quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}`，从档号或文件名拆分回填。著录存 `doc-metadata.json`（按 docId 关联），文档列表/详情附带 `metadata`。
- 校验：必填、日期格式（yyyy-MM-dd）、枚举、数字、档号重复。
- 导出目录：Excel（POI）或 CSV（UTF-8 BOM、防公式注入）；导入 Excel/CSV 按档号或文件名匹配回填，表头认字段名或 key。
- API：`/api/pdf/metadata/**`，本机 token/回环控制。
