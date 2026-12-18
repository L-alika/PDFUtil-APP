package com.pdfutil.pdf.classify;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 智能分类（规则引擎）模型。规则与执行记录持久化到数据目录 classify.json。 */
public class ClassifyModels {

    public static class Condition {
        /** FILENAME_CONTAINS / FILENAME_REGEX / EXTENSION / CONTENT_KEYWORD /
         *  METADATA_EQUALS / METADATA_CONTAINS / PAGE_COUNT_RANGE */
        public String type;
        public String value;
        /** 元数据条件字段 key */
        public String fieldKey;
        public Integer minPages;
        public Integer maxPages;
    }

    public static class Action {
        /** 目标文件夹 id（"0"=根目录）；与 targetFolderName 二选一 */
        public String folderId;
        /** 目标文件夹名（根目录下不存在则创建） */
        public String targetFolderName;
        public String templateId;
        public Map<String, String> metadataValues = new LinkedHashMap<>();
        /** 逗号分隔标签，合并进已有标签 */
        public String tags;
        public String category;
        /** 保管期限建议：永久 / 定期30年 / 定期10年（写入元数据 retention） */
        public String retention;
        /** 密级建议：公开 / 内部 / 秘密 / 机密（写入元数据与文档密级） */
        public String securityLevel;
        /** true 覆盖已有元数据值，false 只填空缺 */
        public boolean overwriteMetadata;
    }

    public static class Rule {
        public String id;
        public String name;
        public boolean enabled = true;
        /** 优先级：数字越小越先；命中多条时最高优先级决定文件夹/模板/期限/密级，标签合并 */
        public int priority = 100;
        /** 新文档入库/监控转换完成后是否自动套用 */
        public boolean autoClassify;
        /** ALL 全部条件满足 / ANY 任一满足 */
        public String matchMode = "ALL";
        public List<Condition> conditions = new ArrayList<>();
        public Action action = new Action();
        public long createdAt;
        public long updatedAt;
    }

    public static class RunItem {
        public String docId;
        public String fileName;
        public List<String> matchedRuleNames = new ArrayList<>();
        public String effectiveRuleName;
        public String fromFolderId;
        public String toFolderId;
        public List<String> appliedActions = new ArrayList<>();
        // 回滚依据
        public String prevTags;
        public String prevCategory;
        public String prevSecurityLevel;
        public String prevTemplateId;
        public Map<String, String> prevMetadata;
        public boolean metadataTouched;
        public boolean rolledBack;
        public String error;
    }

    public static class RunRecord {
        public String id;
        /** MANUAL / AUTO */
        public String trigger;
        public boolean dryRun;
        /** COMPLETED / PARTIAL / ROLLED_BACK / PARTIAL_ROLLBACK */
        public String status;
        public long startedAt;
        public long finishedAt;
        public int scanned;
        public int matched;
        public int applied;
        public int failed;
        public List<RunItem> items = new ArrayList<>();
    }

    public static class RunRequest {
        /** 指定文档；为空=全库 */
        public List<String> docIds = new ArrayList<>();
        /** 指定规则；为空=全部启用规则 */
        public List<String> ruleIds = new ArrayList<>();
        /** 只扫某文件夹（ALL/空=全部） */
        public String folderId;
    }
}
