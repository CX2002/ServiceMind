package aftercare.rag;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import com.knuddels.jtokkit.Encodings;
import com.knuddels.jtokkit.api.EncodingType;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.stereotype.Component;

@Component
class Chunker {
    static final int CAPACITY = 450;
    static final int OVERLAP = 60;
    static final int PARENT_CAPACITY = 650;
    static final int CHILD_CAPACITY = 170;
    private static final double SEMANTIC_THRESHOLD = 0.60;
    private static final int EMBEDDING_BATCH = 32;
    private static final String SENTENCE_END = "。！？；.!?;\n";
    private static final Pattern SENTENCE_BREAK = Pattern.compile("(?:[。！？!?]+|[.](?=\\s)|\\R+)\\s*");
    private final com.knuddels.jtokkit.api.Encoding tokenizer =
            Encodings.newLazyEncodingRegistry().getEncoding(EncodingType.CL100K_BASE);

    List<String> split(String text) {
        return windows(text, CAPACITY, OVERLAP, Boundary.STRUCTURE);
    }

    List<String> fixed(String text) {
        return windows(text, CAPACITY, 0, Boundary.NONE);
    }

    List<String> recursive(String text) {
        return windows(text, CAPACITY, OVERLAP, Boundary.RECURSIVE);
    }

    List<String> parents(String text) {
        return windows(text, PARENT_CAPACITY, 0, Boundary.STRUCTURE);
    }

    List<String> children(String text) {
        return windows(text, CHILD_CAPACITY, 25, Boundary.STRUCTURE);
    }

    private enum Boundary { NONE, STRUCTURE, RECURSIVE }

    private List<String> windows(String text, int capacity, int overlap, Boundary boundary) {
        List<String> chunks = new ArrayList<>();
        // Code-point offsets keep surrogate pairs intact at chunk boundaries.
        int[] offsets = new int[text.codePointCount(0, text.length()) + 1];
        for (int index = 1; index < offsets.length; index++) {
            offsets[index] = offsets[index - 1] + Character.charCount(text.codePointAt(offsets[index - 1]));
        }
        int last = offsets.length - 1;
        for (int start = 0; start < last;) {
            int end = locateEnd(text, offsets, start, last, capacity);
            if (end < last) {
                end = switch (boundary) {
                    case STRUCTURE -> preferBoundary(text, offsets, start, end, capacity);
                    case RECURSIVE -> recursiveBoundary(text, offsets, start, end, capacity);
                    case NONE -> end;
                };
            }
            String chunk = text.substring(offsets[start], offsets[end]).strip();
            if (!chunk.isBlank()) {
                chunks.add(chunk);
            }
            if (end == last) {
                break;
            }
            if (overlap == 0) {
                start = end;
                continue;
            }
            int next = end;
            int minimumNext = start + Math.max(1, (end - start) / 2);
            while (next > minimumNext
                    && count(text.substring(offsets[next - 1], offsets[end])) <= overlap) {
                next--;
            }
            for (int cursor = next; cursor < end; cursor++) {
                if (SENTENCE_END.indexOf(text.charAt(offsets[cursor] - 1)) >= 0) {
                    next = cursor;
                    break;
                }
            }
            start = next;
        }
        return chunks;
    }

    private int locateEnd(String text, int[] offsets, int start, int last, int capacity) {
        int low = start + 1;
        int high = Math.min(last, start + 4096);
        while (low < high) {
            int middle = (low + high + 1) / 2;
            if (count(text.substring(offsets[start], offsets[middle])) <= capacity) {
                low = middle;
            } else {
                high = middle - 1;
            }
        }
        return low;
    }

    private int preferBoundary(String text, int[] offsets, int start, int end, int capacity) {
        int floor = start + (end - start) * 2 / 3;
        int sentence = end;
        for (int cursor = end; cursor > floor; cursor--) {
            int position = offsets[cursor] - 1;
            if (text.charAt(position) == '\n' && position > 0 && text.charAt(position - 1) == '\n') {
                if (count(text.substring(offsets[start], offsets[cursor])) <= capacity) {
                    return cursor;
                }
            }
            if (sentence == end && SENTENCE_END.indexOf(text.charAt(position)) >= 0) {
                sentence = cursor;
            }
        }
        return count(text.substring(offsets[start], offsets[sentence])) <= capacity ? sentence : end;
    }

    private int recursiveBoundary(String text, int[] offsets, int start, int end, int capacity) {
        int floor = start + (end - start) / 2;
        int best = end;
        int priority = 4;
        for (int cursor = end; cursor > floor; cursor--) {
            int position = offsets[cursor] - 1;
            char last = text.charAt(position);
            int rank = last == '\n' ? (position > 0 && text.charAt(position - 1) == '\n' ? 0 : 1)
                    : SENTENCE_END.indexOf(last) >= 0 ? 2 : Character.isWhitespace(last) ? 3 : 4;
            if (rank < priority && count(text.substring(offsets[start], offsets[cursor])) <= capacity) {
                best = cursor;
                priority = rank;
                if (rank == 0) {
                    break;
                }
            }
        }
        return best;
    }

    List<String> semanticUnits(String text) {
        var units = new ArrayList<String>();
        var breaks = SENTENCE_BREAK.matcher(text);
        int start = 0;
        while (breaks.find()) {
            addSemanticUnits(units, text.substring(start, breaks.end()));
            start = breaks.end();
        }
        addSemanticUnits(units, text.substring(start));
        return units;
    }

    private void addSemanticUnits(List<String> units, String span) {
        if (!span.isBlank()) {
            // Preserve separators between sentences and hard-split an oversized sentence.
            if (count(span) <= CAPACITY) {
                units.add(span);
            } else {
                var parts = fixed(span);
                for (int index = 0; index < parts.size(); index++) {
                    units.add(parts.get(index) + (index + 1 < parts.size() ? "\n" : ""));
                }
            }
        }
    }

    List<String> semantic(List<String> units, EmbeddingModel model) {
        if (units.size() < 2) {
            return units.stream().map(String::strip).toList();
        }
        var chunks = new ArrayList<String>();
        var current = new StringBuilder();
        float[] previous = null;
        for (int start = 0; start < units.size(); start += EMBEDDING_BATCH) {
            var batch = units.subList(start, Math.min(start + EMBEDDING_BATCH, units.size()));
            var vectors = model.embed(batch.stream().map(String::strip).toList());
            if (vectors.size() != batch.size()) {
                throw new IllegalStateException("语义分块的向量数量不匹配");
            }
            for (int index = 0; index < batch.size(); index++) {
                String unit = batch.get(index);
                float[] vector = vectors.get(index);
                if (previous != null && (cosine(previous, vector) < SEMANTIC_THRESHOLD
                        || count((current.toString() + unit).strip()) > CAPACITY)) {
                    chunks.add(current.toString().strip());
                    current.setLength(0);
                }
                current.append(unit);
                previous = vector;
            }
        }
        chunks.add(current.toString().strip());
        return chunks;
    }

    private double cosine(float[] left, float[] right) {
        if (left.length != right.length || left.length == 0) {
            throw new IllegalStateException("语义分块的向量维度不匹配");
        }
        double dot = 0;
        double leftNorm = 0;
        double rightNorm = 0;
        for (int index = 0; index < left.length; index++) {
            dot += (double) left[index] * right[index];
            leftNorm += (double) left[index] * left[index];
            rightNorm += (double) right[index] * right[index];
        }
        return leftNorm == 0 || rightNorm == 0 ? 0 : dot / Math.sqrt(leftNorm * rightNorm);
    }

    int count(String text) {
        return tokenizer.countTokensOrdinary(text);
    }
}
