package com.hmdp.ai.rag;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

class KnowledgeDocumentChunksTest {

    @Test
    void 切分保留来源和标题且相同位置的更新使用稳定ID() {
        List<Document> original = chunks("### 停车说明\n商场地下车库可以免费停车两小时。\n### 营业时间\n工作日上午十点开始营业。");
        List<Document> updated = chunks("### 停车说明\n商场地下车库可以免费停车三小时。\n### 营业时间\n工作日上午十点开始营业。");
        assertEquals(2, original.size());
        assertEquals(original.stream().map(Document::getId).toList(), updated.stream().map(Document::getId).toList());
        assertNotEquals(original.get(0).getMetadata().get("contentHash"), updated.get(0).getMetadata().get("contentHash"));
        assertEquals(original.get(1).getMetadata(), updated.get(1).getMetadata());
        assertEquals("停车说明", original.get(0).getMetadata().get("section"));
        assertEquals(1024, original.get(0).getMetadata().get("embeddingDimensions"));
        assertTrue(original.get(0).getMetadata().keySet().containsAll(
                List.of("source", "section", "chunkIndex", "contentHash", "version", "embeddingModel")));
    }

    @Test
    void 不同来源不会生成相同ID且缺失来源直接拒绝() {
        Document first = chunks("### 停车\n商场地下车库提供停车位。").get(0);
        Document second = KnowledgeDocumentChunks.from(
                List.of(new Document("### 停车\n商场地下车库提供停车位。", Map.of("source", "other.md"))), "test-model").get(0);
        assertNotEquals(first.getId(), second.getId());
        assertThrows(IllegalArgumentException.class,
                () -> KnowledgeDocumentChunks.from(List.of(new Document("缺少来源的文档")), "test-model"));
    }

    private List<Document> chunks(String text) {
        return KnowledgeDocumentChunks.from(List.of(new Document(text, Map.of("source", "guide.md"))), "test-model");
    }
}
