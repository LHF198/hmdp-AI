package com.hmdp.ai.rag;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.ai.document.Document;
import org.springframework.ai.transformer.splitter.TokenTextSplitter;
import org.springframework.util.Assert;

import cn.hutool.crypto.digest.DigestUtil;

/** 知识文档按标题和 token 切分，使用稳定 ID 更新同一片段。 */
public final class KnowledgeDocumentChunks {

    public static final int DIMENSIONS = 1024;
    private static final String VERSION = "1";

    private KnowledgeDocumentChunks() {
    }

    public static List<Document> from(List<Document> documents, String embeddingModel) {
        Assert.hasText(embeddingModel, "必须配置 embedding 模型名");
        TokenTextSplitter splitter = TokenTextSplitter.builder().build();
        List<Document> chunks = new ArrayList<>();
        for (Document document : documents) {
            String source = (String) document.getMetadata().get("source");
            Assert.hasText(source, "知识文档必须包含 source");
            Assert.notNull(document.getText(), "知识文档正文不能为空");
            int sectionIndex = 0;
            // shortcut: 标题按行识别，出现代码围栏内的标题时需改用 Markdown 解析器。
            for (String sectionText : document.getText().split("(?m)(?=^#{1,6}\\s+)")) {
                if (sectionText.isBlank()) {
                    continue;
                }
                String section = sectionText.lines().findFirst().orElse(source).replaceFirst("^#{1,6}\\s+", "");
                List<Document> parts = splitter.split(List.of(new Document(sectionText)));
                for (int i = 0; i < parts.size(); i++) {
                    String text = parts.get(i).getText();
                    String id = UUID.nameUUIDFromBytes((source + "\n" + sectionIndex + "\n" + i)
                            .getBytes(StandardCharsets.UTF_8)).toString();
                    chunks.add(new Document(id, text, Map.of(
                            "source", source, "section", section, "chunkIndex", i,
                            "contentHash", DigestUtil.sha256Hex(text), "version", VERSION,
                            "embeddingModel", embeddingModel, "embeddingDimensions", DIMENSIONS)));
                }
                sectionIndex++;
            }
        }
        return chunks;
    }
}
