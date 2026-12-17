package aftercare.rag;

import java.io.IOException;
import java.security.Principal;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.NO_CONTENT;
import static org.springframework.http.HttpStatus.NOT_FOUND;
import static org.springframework.http.MediaType.MULTIPART_FORM_DATA_VALUE;

@RestController
@RequestMapping("/api")
class KnowledgeController {
    private static final Pattern FOLLOW_UP = Pattern.compile(
            "^(那(么)?|所以|接下来|如果还|还(有|是|能|需要|不)|这(个|种|样|一步|是)|它|上面|刚才|第二步|下一步|怎么处理|怎么办|如何处理|要多久)");
    private final KnowledgeBase knowledgeBase;
    private final KeywordIndex index;
    private final AnswerService answers;
    private final WorkspaceStore workspace;
    private final ConversationStore conversations;

    KnowledgeController(KnowledgeBase knowledgeBase, KeywordIndex index, AnswerService answers, WorkspaceStore workspace,
            ConversationStore conversations) {
        this.knowledgeBase = knowledgeBase;
        this.index = index;
        this.answers = answers;
        this.workspace = workspace;
        this.conversations = conversations;
    }

    record Question(String question, String product, Long libraryId) {}
    record ConversationQuestion(String conversationId, long revision, String question, String product, Long libraryId) {}

    @GetMapping("/libraries")
    List<WorkspaceStore.Library> libraries() {
        return workspace.libraries();
    }

    record LibraryInput(Long id, String name, List<String> documents) {}

    @PostMapping("/admin/libraries")
    WorkspaceStore.Library saveLibrary(@RequestBody LibraryInput input, Principal actor) throws IOException {
        if (input.documents() == null) throw new IllegalArgumentException("缺少资料列表");
        for (String id : input.documents()) {
            if (id == null || !id.matches("[0-9a-f]{64}") || !index.containsDocument(id))
                throw new IllegalArgumentException("资料不存在，请刷新后重试");
        }
        return workspace.saveLibrary(input.id(), input.name(), input.documents(), actor.getName());
    }

    @GetMapping("/documents")
    List<KeywordIndex.DocumentSummary> documents() throws IOException {
        return index.documents();
    }

    @PostMapping(path = "/documents", consumes = MULTIPART_FORM_DATA_VALUE)
    KnowledgeBase.ImportResult ingest(@RequestParam("file") MultipartFile file,
            @RequestParam(name = "product", defaultValue = "") String product,
            @RequestParam(name = "strategy", defaultValue = "structured") String strategy, Principal actor)
            throws IOException {
        if (file.isEmpty() || file.getOriginalFilename() == null) {
            throw new IllegalArgumentException("请选择要导入的文件");
        }
        String submitted = file.getOriginalFilename().replace('\\', '/');
        String filename = submitted.substring(submitted.lastIndexOf('/') + 1).strip();
        if (filename.isBlank() || filename.length() > 255 || filename.chars().anyMatch(Character::isISOControl)) {
            throw new IllegalArgumentException("文件名无效");
        }
        KnowledgeBase.ImportResult result;
        try {
            result = knowledgeBase.ingest(filename, KnowledgeBase.normalizeProduct(product), file.getBytes(),
                    ChunkStrategy.from(strategy));
        } catch (RuntimeException | IOException ex) {
            workspace.audit(actor.getName(), "DOCUMENT_IMPORT", "", false);
            throw ex;
        }
        workspace.audit(actor.getName(), "DOCUMENT_IMPORT", result.documentId(), true);
        return result;
    }

    @GetMapping("/documents/{id}/chunks")
    List<KnowledgeChunk> chunks(@PathVariable String id) throws IOException {
        validateDocumentId(id);
        var chunks = index.chunks(id, KnowledgeBase.MAX_CHUNKS);
        if (chunks.isEmpty()) {
            throw new ResponseStatusException(NOT_FOUND, "没有找到已入库的文档");
        }
        return chunks;
    }

    @DeleteMapping("/documents/{id}")
    @ResponseStatus(NO_CONTENT)
    void delete(@PathVariable String id, Principal actor) throws IOException {
        validateDocumentId(id);
        try {
            knowledgeBase.delete(id);
            workspace.unlinkDocument(id);
        } catch (RuntimeException | IOException ex) {
            workspace.audit(actor.getName(), "DOCUMENT_DELETE", id, false);
            throw ex;
        }
        workspace.audit(actor.getName(), "DOCUMENT_DELETE", id, true);
    }

    @PostMapping(path = "/documents/{id}/strategy", consumes = MULTIPART_FORM_DATA_VALUE)
    KnowledgeBase.ImportResult changeStrategy(@PathVariable String id, @RequestParam("strategy") String strategy,
            @RequestParam(name = "file", required = false) MultipartFile file, Principal actor) throws IOException {
        validateDocumentId(id);
        KnowledgeBase.ImportResult result;
        try {
            result = knowledgeBase.changeStrategy(id, ChunkStrategy.from(strategy),
                    file == null || file.isEmpty() ? null : file.getBytes());
        } catch (RuntimeException | IOException ex) {
            workspace.audit(actor.getName(), "DOCUMENT_REINDEX", id, false);
            throw ex;
        }
        workspace.audit(actor.getName(), "DOCUMENT_REINDEX", id, true);
        return result;
    }

    private static void validateDocumentId(String id) {
        if (!id.matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("文档 ID 格式无效");
        }
    }

    @PostMapping("/ask")
    AnswerService.Answer ask(@RequestBody Question request, Principal actor) throws IOException {
        String question = validateQuestion(request.question());
        String product = KnowledgeBase.normalizeProduct(request.product() == null ? "" : request.product());
        return answer(question, product, "", actor, request.libraryId());
    }

    @GetMapping("/conversations")
    List<ConversationStore.Summary> conversations(Principal actor) {
        return conversations.list(actor.getName());
    }

    @GetMapping("/conversations/{id}")
    ConversationStore.Conversation conversation(@PathVariable UUID id, Principal actor) {
        return conversations.open(actor.getName(), id.toString());
    }

    @PostMapping("/conversations/messages")
    ConversationStore.SavedTurn send(@RequestBody ConversationQuestion request, Principal actor) throws IOException {
        String question = validateQuestion(request.question());
        String product = KnowledgeBase.normalizeProduct(request.product() == null ? "" : request.product());
        String id = request.conversationId() == null ? null : UUID.fromString(request.conversationId()).toString();
        if (id == null ? request.revision() != 0 : request.revision() < 1) {
            throw new IllegalArgumentException("对话版本无效，请重新打开对话");
        }
        String previousQuestion = "";
        boolean selection = false;
        if (id != null) {
            var history = conversations.recent(actor.getName(), id, request.revision());
            if (!history.isEmpty() && !java.util.Objects.equals(history.getLast().answer().libraryId(), request.libraryId())) {
                throw new IllegalArgumentException("切换知识库后请新建对话");
            }
            var last = history.isEmpty() ? null : history.getLast();
            if (last != null && !last.answer().options().isEmpty()
                    && !workspace.blocked(last.question())
                    && last.answer().options().contains(question.toLowerCase(java.util.Locale.ROOT))) {
                // Resume the pending fault without reintroducing conflicting model names.
                selection = true;
                product = question.toLowerCase(java.util.Locale.ROOT);
                previousQuestion = withoutModels(last.question(), last.answer().options());
            } else if (isFollowUp(question)) {
                for (int i = history.size() - 1; i >= 0; i--) {
                    var previous = history.get(i);
                    if (!isFollowUp(previous.question()) && !workspace.blocked(previous.question())) {
                        previousQuestion = previous.question();
                        if (i > 0 && previous.question().equalsIgnoreCase(previous.product())) {
                            var pending = history.get(i - 1);
                            if (pending.answer().options().contains(previous.product()) && !workspace.blocked(pending.question())) {
                                previousQuestion += " " + withoutModels(pending.question(), pending.answer().options());
                            }
                        }
                        if (product.isEmpty()) {
                            product = previous.product();
                        }
                        break;
                    }
                }
            }
        }
        String effective = selection ? question + " " + previousQuestion : question;
        var result = answer(effective, product, selection ? "" : previousQuestion, actor, request.libraryId());
        if (!result.scope().isBlank()) product = result.scope();
        return conversations.save(actor.getName(), id, request.revision(), new ConversationStore.Turn(question, product, result));
    }

    private static String withoutModels(String question, List<String> options) {
        for (String option : options) {
            question = question.replaceAll("(?i)(?<![a-z0-9])" + Pattern.quote(option)
                    + "(?![a-z0-9])", " ");
        }
        return question.strip();
    }

    private static boolean isFollowUp(String question) {
        return QueryPlan.identifiers(question).isEmpty() && FOLLOW_UP.matcher(question).find();
    }

    private static String validateQuestion(String question) {
        if (question == null || question.isBlank() || question.length() > 1000) {
            throw new IllegalArgumentException("请输入 1 至 1000 字符的问题");
        }
        return question.strip();
    }

    private AnswerService.Answer answer(String question, String product, String previousQuestion, Principal actor, Long libraryId)
            throws IOException {
        if (workspace.blocked(question)) {
            workspace.audit(actor.getName(), "ASK_BLOCKED", "", false);
            throw new ResponseStatusException(BAD_REQUEST, "问题包含受限制的内容，请调整后重试");
        }
        AnswerService.Answer result;
        try {
            result = libraryId != null
                    ? answers.ask(question, product, previousQuestion, java.util.Set.copyOf(workspace.library(libraryId).documents()))
                    : previousQuestion.isEmpty() ? answers.ask(question, product)
                    : answers.ask(question, product, previousQuestion);
        } catch (RuntimeException | IOException ex) {
            workspace.audit(actor.getName(), "ASK", "", false);
            throw ex;
        }
        var checked = Stream.concat(Stream.of(result.answer()), result.citations().stream()
                .flatMap(source -> Stream.of(source.excerpt(), source.title(), source.filename())));
        if (workspace.blocked(checked.toArray(String[]::new))) {
            workspace.audit(actor.getName(), "ANSWER_BLOCKED", "", false);
            return new AnswerService.Answer("生成内容包含受限制的信息，无法展示。", List.of()).inLibrary(libraryId);
        }
        workspace.audit(actor.getName(), "ASK", "", true);
        boolean admin = actor instanceof org.springframework.security.core.Authentication auth
                && auth.getAuthorities().stream().anyMatch(role -> role.getAuthority().equals("ROLE_ADMIN"));
        return (admin ? result : result.withoutTrace()).inLibrary(libraryId);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalidInput(IllegalArgumentException exception) {
        return ProblemDetail.forStatusAndDetail(BAD_REQUEST, exception.getMessage());
    }
}
