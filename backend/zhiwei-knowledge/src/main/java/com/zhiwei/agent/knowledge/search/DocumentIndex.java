package com.zhiwei.agent.knowledge.search;

import com.zhiwei.agent.knowledge.entity.KbDocument;
import lombok.Data;
import org.springframework.data.annotation.Id;
import org.springframework.data.elasticsearch.annotations.Document;
import org.springframework.data.elasticsearch.annotations.Field;
import org.springframework.data.elasticsearch.annotations.FieldType;
import org.springframework.data.elasticsearch.annotations.WriteTypeHint;

/**
 * 文档全文索引，对应 ES 索引 kb_document，一篇文档一条记录。
 * <p>
 * 只存检索需要的字段，不存解析后的 chunk（chunk 在 Python 侧）；正文用于全文搜索与摘要。
 * 这里的注解是映射的来源，但索引不是靠 ES 自动创建：{@link SearchIndexManager} 按注解生成映射，
 * 再把标题和正文的分词器换成 IK（入库 ik_max_word 细粒度、查询 ik_smart 粗粒度），ES 没装 IK 时退回 standard。
 * <p>
 * 写入方：{@code DocumentSearchService#index}（解析成功回调、重建索引）；
 * 读取方：用户端全文搜索、Python 的 document_lookup 工具（经内部接口）。
 */
@Data
// 不写 _class：索引只存这一种文档，类型提示是多余的字段
@Document(indexName = "kb_document", writeTypeHint = WriteTypeHint.FALSE)
public class DocumentIndex {

    /** ES 文档 ID，取 kb_document.id 的字符串形式。同一 ID 再次写入即覆盖，重建索引天然幂等。 */
    @Id
    private String id;

    /** 所属知识库 ID。Keyword 类型不分词，用于精确过滤"只搜某个知识库"。 */
    @Field(type = FieldType.Keyword)
    private String kbId;

    /** 文档所有者 ID。Keyword 类型，用户端搜索时强制按它过滤，保证只能搜到自己的文档。 */
    @Field(type = FieldType.Keyword)
    private String ownerId;

    /** 密级，用于检索时过滤（权限判断在 MySQL 侧，ES 只做范围过滤）；旧索引里没有这个字段的按"内部"处理。 */
    @Field(type = FieldType.Integer)
    private Integer securityLevel;

    /** 文档标题。分词索引（分词器见 {@link SearchIndexManager}），检索时权重是正文的 2 倍。 */
    @Field(type = FieldType.Text, analyzer = "standard")
    private String title;

    /** 解析后的全文，与对象存储里的 {@code extracted/{documentId}.txt} 一致。分词索引，也用于截取命中摘要。 */
    @Field(type = FieldType.Text, analyzer = "standard")
    private String content;

    /** 由文档元数据和解析后的全文组装一条索引记录。 */
    public static DocumentIndex of(KbDocument document, String content) {
        DocumentIndex index = new DocumentIndex();
        index.setId(String.valueOf(document.getId()));
        index.setKbId(String.valueOf(document.getKbId()));
        index.setOwnerId(String.valueOf(document.getOwnerId()));
        index.setSecurityLevel(document.getSecurityLevel() == null ? 2 : document.getSecurityLevel());
        index.setTitle(document.getTitle());
        index.setContent(content);
        return index;
    }
}
