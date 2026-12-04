package com.novel.system.ai.rag;

import dev.langchain4j.data.embedding.Embedding;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.model.embedding.EmbeddingModel;
import com.novel.system.config.LangChainConfig;
import com.novel.system.config.MilvusVectorConfig;
import com.novel.system.entity.mysql.LlmConfig;
import com.novel.system.service.llm.LlmConfigService;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 向量化服务 - 基于LangChain4j EmbeddingModel
 * 将文本转为向量，用于RAG语义检索
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class EmbeddingService {
    
    private final LangChainConfig langChainConfig;
    private final LlmConfigService llmConfigService;
    private final MilvusVectorConfig vectorConfig;

    @Value("${embedding.max-input-chars:2000}")
    private int maxInputChars;

    /**
     * 是否允许降级向量：模型池里没有可用 embedding 模型（或调用失败）时，
     * 用确定性哈希向量兜底，保证向量库写入链路仍然可用。
     */
    @Value("${embedding.fallback-enabled:true}")
    private boolean fallbackEnabled;

    /** 降级向量维度，0 表示取 Milvus 集合配置的维度。 */
    @Value("${embedding.fallback-dimension:0}")
    private int fallbackDimension;

    /** 每个 token 对应的字符数（中文文本估算） */
    private static final double CHARS_PER_TOKEN = 1.5;

    @PostConstruct
    public void init() {
        log.info("EmbeddingService初始化: 向量维度={}, 最大输入字符数={}",
                 vectorConfig.getDimension(), maxInputChars);
    }

    /**
     * 将单个文本转为向量
     */
    public float[] embed(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("文本为空");
        }
        EmbeddingModel model = getEmbeddingModel();
        if (model == null) {
            return fallbackVector(text, "未配置可用的 Embedding 模型");
        }

        // 截断超长文本（DashScope text-embedding-v2 上限 2048 tokens）
        int maxTokens = 512;
        int maxChars = (int) (maxTokens * CHARS_PER_TOKEN);
        String truncated = text.length() > maxChars ? text.substring(0, maxChars) : text;
        long start = System.currentTimeMillis();
        Embedding embedding;
        try {
            embedding = model.embed(truncated).content();
        } catch (Exception e) {
            return fallbackVector(truncated, "Embedding 模型调用失败: " + e.getMessage());
        }
        long elapsed = System.currentTimeMillis() - start;

        float[] vector = embedding.vector();
        validateVector(vector);

        log.info("Embedding完成: 文本长度={}, 向量维度={}, 耗时={}ms",
                 truncated.length(), vector.length, elapsed);
        return vector;
    }
    
    /**
     * 对超长文本做分段嵌入 + 最大值池化（max pooling）
     * 解决单向量截断丢失信息的问题
     */
    public float[] embedLongText(String text) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("文本为空");
        }

        // 短文本直接嵌入
        if (text.length() <= maxInputChars) {
            return embed(text);
        }

        // 按段落/句号分段
        List<String> chunks = splitText(text, maxInputChars);
        log.info("长文本分块嵌入: 总长度={}, 分{}块", text.length(), chunks.size());

        // 批量嵌入
        List<float[]> vectors = embedAll(chunks);

        // 最大值池化：取所有 chunk 向量逐维最大值
        int dim = vectors.get(0).length;
        float[] pooled = new float[dim];
        for (float[] vec : vectors) {
            for (int i = 0; i < dim; i++) {
                pooled[i] = Math.max(pooled[i], vec[i]);
            }
        }
        validateVector(pooled);
        return pooled;
    }

    /**
     * 将长文本按段落/句号分割为不超过 maxLen 的块
     */
    private List<String> splitText(String text, int maxLen) {
        List<String> chunks = new ArrayList<>();
        String[] paragraphs = text.split("\n+");
        StringBuilder current = new StringBuilder();
        for (String para : paragraphs) {
            if (current.length() + para.length() + 1 > maxLen && current.length() > 0) {
                chunks.add(current.toString().trim());
                current.setLength(0);
            }
            if (para.length() > maxLen) {
                if (current.length() > 0) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                String[] sentences = para.split("(?<=[。！？.!?])");
                for (String sent : sentences) {
                    if (current.length() + sent.length() > maxLen && current.length() > 0) {
                        chunks.add(current.toString().trim());
                        current.setLength(0);
                    }
                    current.append(sent);
                }
            } else {
                current.append(para).append("\n");
            }
        }
        if (current.length() > 0) {
            chunks.add(current.toString().trim());
        }
        return chunks;
    }

    /**
     * 批量将文本转为向量
     */
    public List<float[]> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return new ArrayList<>();
        }
        EmbeddingModel model = getEmbeddingModel();
        if (model == null) {
            List<float[]> fallback = new ArrayList<>();
            for (String text : texts) {
                fallback.add(fallbackVector(text, "未配置可用的 Embedding 模型"));
            }
            return fallback;
        }

        List<TextSegment> segments = new ArrayList<>();
        int maxTokens = 512;
        int maxChars = (int) (maxTokens * CHARS_PER_TOKEN);
        for (String text : texts) {
            String truncated = text.length() > maxChars ? text.substring(0, maxChars) : text;
            segments.add(TextSegment.from(truncated));
        }

        List<Embedding> embeddings;
        try {
            embeddings = model.embedAll(segments).content();
        } catch (Exception e) {
            List<float[]> fallback = new ArrayList<>();
            for (String text : texts) {
                fallback.add(fallbackVector(text, "Embedding 模型批量调用失败: " + e.getMessage()));
            }
            return fallback;
        }
        List<float[]> result = new ArrayList<>();
        for (Embedding e : embeddings) {
            float[] vector = e.vector();
            validateVector(vector);
            result.add(vector);
        }
        return result;
    }

    /**
     * 降级向量：模型池无可用 embedding 服务时，用确定性字符哈希向量兜底。
     *
     * <p>语义边界：哈希向量只保证「同一文本 → 同一向量」（可 upsert、可命中自身），
     * 不具备语义相似度，检索结果不能当作语义相关性使用，因此每次降级都必须打 WARN 日志。
     */
    private float[] fallbackVector(String text, String reason) {
        if (!fallbackEnabled) {
            throw new IllegalStateException(
                "Embedding 不可用且未开启降级: " + reason);
        }
        int dimension = fallbackDimension > 0 ? fallbackDimension : vectorConfig.getDimension();
        float[] vector = hashEmbedding(text, dimension);
        log.warn("Embedding 降级为哈希向量: 原因={}, 维度={}, 文本长度={}（无语义相似度，仅保证向量库链路可用）",
                reason, dimension, text == null ? 0 : text.length());
        return vector;
    }

    /**
     * 确定性字符哈希向量：字符与相邻二元组各贡献一次带符号累加，最后做 L2 归一化。
     */
    public static float[] hashEmbedding(String text, int dimension) {
        if (text == null || text.isEmpty()) {
            throw new IllegalArgumentException("文本为空，无法生成降级向量");
        }
        if (dimension <= 0) {
            throw new IllegalArgumentException("向量维度必须为正数: " + dimension);
        }
        float[] vector = new float[dimension];
        for (int i = 0; i < text.length(); i++) {
            accumulate(vector, dimension, text.charAt(i));
            if (i + 1 < text.length()) {
                accumulate(vector, dimension, (long) text.charAt(i) * 31L + text.charAt(i + 1));
            }
        }
        double sum = 0;
        for (float v : vector) {
            sum += (double) v * v;
        }
        if (sum <= 0) {
            vector[0] = 1f;
            return vector;
        }
        double norm = Math.sqrt(sum);
        for (int i = 0; i < vector.length; i++) {
            vector[i] = (float) (vector[i] / norm);
        }
        return vector;
    }

    private static void accumulate(float[] vector, int dimension, long token) {
        long h = token * 0x9E3779B97F4A7C15L;
        h ^= (h >>> 29);
        int bucket = (int) Math.floorMod(h, dimension);
        float sign = ((h >>> 63) == 0) ? 1f : -1f;
        vector[bucket] += sign;
    }
    
    /**
     * 校验向量有效性：非null、非空、非全零
     * @param vector 待校验向量
     * @throws IllegalArgumentException 向量无效时
     */
    public static void validateVector(float[] vector) {
        if (vector == null) {
            throw new IllegalArgumentException("向量为null");
        }
        if (vector.length == 0) {
            throw new IllegalArgumentException("向量为空数组");
        }
        boolean allZero = true;
        for (float v : vector) {
            if (v != 0.0f) {
                allZero = false;
                break;
            }
        }
        if (allZero) {
            throw new IllegalArgumentException("向量全为零，Embedding模型可能未正确配置");
        }
    }

    /**
     * 获取EmbeddingModel
     * 优先查找 usageType=embedding 的配置，找不到再回退到 all
     */
    private EmbeddingModel getEmbeddingModel() {
        try {
            // 1. 优先查找专门配置的向量化模型
            LlmConfig config = llmConfigService.getAnyActiveConfig("embedding");
            if (config != null) {
                log.info("使用专用向量化模型: {}", config.getModelName());
                return langChainConfig.createEmbeddingModel(config);
            }
            // 2. 回退到 all 用途的配置
            config = llmConfigService.getAnyActiveConfig("all");
            if (config == null) {
                log.warn("未找到任何活跃LLM配置，返回null");
                return null;
            }
            log.warn("未找到usageType=embedding的配置，回退使用聊天模型配置: {}", config.getModelName());
            return langChainConfig.createEmbeddingModel(config);
        } catch (Exception e) {
            log.error("获取EmbeddingModel失败", e);
            return null;
        }
    }
}
