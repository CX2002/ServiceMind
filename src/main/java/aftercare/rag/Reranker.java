package aftercare.rag;

import java.util.HashSet;
import java.util.List;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_GATEWAY;

@Component
class Reranker {
    private final RestClient client;
    private final String url;

    Reranker(RestClient.Builder builder, @Value("${rag.rerank.url}") String url) {
        this.client = builder.build();
        this.url = url;
    }

    List<KnowledgeChunk> rank(String question, List<KnowledgeChunk> chunks, int limit) {
        int topN = Math.min(limit, chunks.size());
        var documents = chunks.stream().map(chunk -> chunk.title() + "\n" + chunk.text()).toList();
        RankResult[] response;
        try {
            response = client.post().uri(url).contentType(MediaType.APPLICATION_JSON)
                    .body(new RankRequest(question, documents, true))
                    .retrieve().body(RankResult[].class);
        } catch (RestClientException ex) {
            throw new ResponseStatusException(BAD_GATEWAY, "重排序服务暂不可用", ex);
        }
        if (response == null || response.length != chunks.size()) {
            throw new ResponseStatusException(BAD_GATEWAY, "重排序服务返回了不完整的结果");
        }
        var indices = new HashSet<Integer>();
        var ranked = java.util.Arrays.stream(response).map(result -> {
            Integer index = result == null ? null : result.index();
            if (index == null || index < 0 || index >= chunks.size() || !indices.add(index)) {
                throw new ResponseStatusException(BAD_GATEWAY, "重排序服务返回了无效的片段序号");
            }
            return chunks.get(index);
        }).toList();
        return ranked.subList(0, topN);
    }

    record RankRequest(String query, List<String> texts, boolean truncate) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    record RankResult(Integer index) {}
}
