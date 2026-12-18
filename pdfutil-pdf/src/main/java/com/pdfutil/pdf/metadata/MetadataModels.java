package com.pdfutil.pdf.metadata;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 档案元数据模板与著录记录模型。 */
public class MetadataModels {

    public static class FieldDef {
        public String key;
        public String label;
        /** TEXT / DATE / ENUM / NUMBER */
        public String type = "TEXT";
        public boolean required;
        public String defaultValue;
        public List<String> options = new ArrayList<>();
        public FieldDef() {}
        public FieldDef(String key, String label, String type, boolean required, String def, String... opts) {
            this.key = key; this.label = label; this.type = type; this.required = required;
            this.defaultValue = def;
            for (String o : opts) this.options.add(o);
        }
    }

    public static class Template {
        public String id;
        public String name;
        public String description;
        public boolean builtin;
        public List<FieldDef> fields = new ArrayList<>();
    }

    public static class DocMetadata {
        public String docId;
        public String fileName;
        public String templateId;
        public Map<String, String> values = new LinkedHashMap<>();
        public String updatedAt;
    }

    public static class ApplyRequest {
        public String templateId;
        public List<String> docIds = new ArrayList<>();
        /** 与 docIds 二选一：按文件夹取文档（ALL=全部） */
        public String folderId;
        public Map<String, String> commonValues = new LinkedHashMap<>();
        /** 档号提取模式，如 {quanzongHao}-{muluHao}-{anjuanHao}-{jianHao}；为空不提取 */
        public String extractPattern;
        /** true 覆盖已有值，false 只填空缺 */
        public boolean overwrite;
    }

    public static class SaveRecordRequest {
        public String templateId;
        public Map<String, String> values = new LinkedHashMap<>();
    }

    public static class Issue {
        public String docId;
        public String fileName;
        public String fieldKey;
        public String fieldLabel;
        public String message;
        public Issue() {}
        public Issue(String docId, String fileName, String k, String l, String m) {
            this.docId = docId; this.fileName = fileName; this.fieldKey = k; this.fieldLabel = l; this.message = m;
        }
    }
}
