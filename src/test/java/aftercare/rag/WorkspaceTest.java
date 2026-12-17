package aftercare.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.ImportAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.JdbcTemplateAutoConfiguration;
import org.springframework.boot.autoconfigure.sql.init.SqlInitializationAutoConfiguration;
import org.springframework.boot.autoconfigure.transaction.TransactionAutoConfiguration;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = {WorkspaceController.class, KnowledgeController.class, TicketController.class, OperationsController.class})
@Import({WorkspaceSecurity.class, WorkspaceStore.class, ConversationStore.class, OperationsReport.class})
@ImportAutoConfiguration({DataSourceAutoConfiguration.class, JdbcTemplateAutoConfiguration.class,
        DataSourceTransactionManagerAutoConfiguration.class, SqlInitializationAutoConfiguration.class,
        TransactionAutoConfiguration.class})
@TestPropertySource(properties = "spring.datasource.url=jdbc:h2:mem:workspace-test;DB_CLOSE_DELAY=-1")
class WorkspaceTest {
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @MockitoBean KnowledgeBase knowledgeBase;
    @MockitoBean KeywordIndex keywordIndex;
    @MockitoBean AnswerService answerService;

    @Test
    void countsSymptomsWithoutDuplicatingExplicitFaults() {
        assertThat(OperationsReport.faultLabels("A100 卡纸，纸张卡住")).containsExactly("卡纸");
        assertThat(OperationsReport.faultLabels("A100 卡纸，E03 和 e03")).containsExactly("E03");
        assertThat(OperationsReport.faultLabels("A200 耗材灯常亮")).containsExactly("指示灯异常");
        assertThat(OperationsReport.faultLabels("A100 如何安装？")).isEmpty();
    }

    @Test
    void groupsRefusalsByUnambiguousModelOnly() {
        assertThat(OperationsReport.faultModel("", "A100 报 E03 怎么处理？")).isEqualTo("A100");
        assertThat(OperationsReport.faultModel("", "A100 和 A200 报 E03")).isEqualTo("未指定型号");
        assertThat(OperationsReport.faultModel("", "E1043")).isEqualTo("未指定型号");
        assertThat(OperationsReport.faultModel("a200", "E03")).isEqualTo("A200");
    }

    @Test
    void loginCanLoadTicketModuleWithoutSession() throws Exception {
        mvc.perform(get("/operations.js")).andExpect(status().isOk());
        mvc.perform(get("/tickets.js")).andExpect(status().isOk());
        mvc.perform(get("/api/tickets")).andExpect(status().isUnauthorized());
    }

    @Test
    void checksPermissionsRevokesSessionsAndAuditsManagedContent() throws Exception {
        mvc.perform(get("/api/documents")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/conversations")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/setup").contentType(APPLICATION_JSON).content("{}")).andExpect(status().isForbidden());
        var visitor = session(null);
        assertThat(visitor.info.path("setupRequired").asBoolean()).isTrue();
        String firstAdmin = """
                {"username":"Admin","password":"a"}
                """;
        mvc.perform(post("/api/setup").session(visitor.cookie).header(visitor.header(), visitor.csrf())
                .contentType(APPLICATION_JSON).content(firstAdmin)).andExpect(status().isNoContent());
        mvc.perform(post("/api/setup").session(visitor.cookie).header(visitor.header(), visitor.csrf())
                .contentType(APPLICATION_JSON).content(firstAdmin)).andExpect(status().isConflict());

        var admin = login(visitor, "ADMIN", "a");
        assertThat(admin.info.path("admin").asBoolean()).isTrue();
        mvc.perform(post("/api/admin/users").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content("""
                        {"username":"employee","password":"b","role":"USER"}
                        """)).andExpect(status().isNoContent());
        mvc.perform(post("/api/admin/terms").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content("{\"term\":\"InternalCode\"}")).andExpect(status().isNoContent());
        mvc.perform(post("/api/admin/topics").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content("{\"question\":\"A100 报 E03 怎么处理？\",\"position\":1}"))
                .andExpect(status().isNoContent());

        var employee = login(session(null), "employee", "b");
        mvc.perform(get("/api/admin/users").session(employee.cookie)).andExpect(status().isForbidden());
        mvc.perform(post("/api/documents").session(employee.cookie).header(employee.header(), employee.csrf()))
                .andExpect(status().isForbidden());
        String documentId = "a".repeat(64);
        String strategyPath = "/api/documents/" + documentId + "/strategy";
        mvc.perform(multipart(strategyPath).session(employee.cookie).header(employee.header(), employee.csrf())
                .param("strategy", "fixed")).andExpect(status().isForbidden());
        mvc.perform(multipart(strategyPath).session(admin.cookie).param("strategy", "fixed"))
                .andExpect(status().isForbidden());
        when(knowledgeBase.changeStrategy(documentId, ChunkStrategy.FIXED, null))
                .thenReturn(new KnowledgeBase.ImportResult(documentId, 3, false, "fixed", 0));
        mvc.perform(multipart(strategyPath).session(admin.cookie).header(admin.header(), admin.csrf())
                .param("strategy", "fixed")).andExpect(status().isOk()).andExpect(jsonPath("$.strategy").value("fixed"));
        mvc.perform(get("/api/admin/logs").session(admin.cookie).param("action", "DOCUMENT_REINDEX"))
                .andExpect(jsonPath("$[0].target").value(documentId))
                .andExpect(jsonPath("$[0].success").value(true));
        mvc.perform(delete("/api/documents/" + documentId).session(employee.cookie)
                .header(employee.header(), employee.csrf())).andExpect(status().isForbidden());
        mvc.perform(delete("/api/documents/" + documentId).session(admin.cookie))
                .andExpect(status().isForbidden());
        mvc.perform(delete("/api/documents/" + documentId).session(admin.cookie).header(admin.header(), admin.csrf()))
                .andExpect(status().isNoContent());
        verify(knowledgeBase).delete(documentId);
        mvc.perform(get("/api/admin/logs").session(admin.cookie).param("action", "DOCUMENT_DELETE"))
                .andExpect(jsonPath("$[0].target").value(documentId))
                .andExpect(jsonPath("$[0].success").value(true));
        mvc.perform(get("/api/hot-topics").session(employee.cookie))
                .andExpect(jsonPath("$[0].position").value(1));
        mvc.perform(post("/api/ask").session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content("{\"question\":\"查询 ｉｎｔｅｒｎａｌｃｏｄｅ\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(answerService);
        mvc.perform(get("/api/admin/logs").session(admin.cookie).param("action", "ASK_BLOCKED")
                        .param("actor", "Employee").param("success", "false"))
                .andExpect(jsonPath("$[0].actor").value("employee"))
                .andExpect(jsonPath("$[0].target").value(""));
        mvc.perform(get("/api/admin/logs").session(admin.cookie).param("action", "ASK_BLOCKED")
                        .param("success", "true"))
                .andExpect(jsonPath("$.length()").value(0));

        checkConversationHistory(employee, admin);
        checkClarification(employee, admin);
        checkLibraries(employee, admin);

        mvc.perform(put("/api/admin/users/employee").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content("{\"role\":\"USER\",\"enabled\":true,\"password\":\"c\"}"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/hot-topics").session(employee.cookie)).andExpect(status().isUnauthorized());
        employee = login(session(null), "employee", "c");
        mvc.perform(put("/api/admin/users/employee").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content("{\"role\":\"USER\",\"enabled\":false}"))
                .andExpect(status().isNoContent());
        mvc.perform(get("/api/hot-topics").session(employee.cookie)).andExpect(status().isUnauthorized());
    }

    private void checkLibraries(SessionInfo employee, SessionInfo admin) throws Exception {
        String path = "/api/admin/libraries";
        String doc = "a".repeat(64);
        when(keywordIndex.containsDocument(doc)).thenReturn(true);
        String data = json.writeValueAsString(Map.of("name","安装资料", "documents", List.of(doc,doc)));
        mvc.perform(post(path).session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(data)).andExpect(status().isForbidden());
        var saved = mvc.perform(post(path).session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content(data)).andExpect(status().isOk())
                .andExpect(jsonPath("$.documents.length()").value(1)).andReturn();
        long id = json.readTree(saved.getResponse().getContentAsByteArray()).path("id").asLong();
        mvc.perform(post(path).session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content(data)).andExpect(status().isConflict());
        mvc.perform(get("/api/libraries").session(employee.cookie))
                .andExpect(jsonPath("$[0].name").value("安装资料"));
        mvc.perform(post(path).session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of("id",id,
                        "name","新资料", "documents",List.of()))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.documents.length()").value(0));
    }

    private void checkClarification(SessionInfo employee, SessionInfo admin) throws Exception {
        String path = "/api/conversations/messages";
        var options = new AnswerService.Answer("请选择型号", List.of(), List.of("a100", "a200"), "", null);
        when(answerService.ask("E03？", "")).thenReturn(options);
        var first = mvc.perform(post(path).session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of("question", "E03？"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.turn.answer.options[1]").value("a200")).andReturn();
        String id = json.readTree(first.getResponse().getContentAsByteArray()).at("/conversation/id").asText();
        var trace = new AnswerService.Trace(1, 2, 1, 17, List.of());
        var result = new AnswerService.Answer("后盖", List.of(), List.of(), "a100", trace);
        when(answerService.ask("A100 E03？", "a100")).thenReturn(result);
        mvc.perform(post(path).session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "conversationId", id, "revision", 1, "question", "A100"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.turn.product").value("a100"))
                .andExpect(jsonPath("$.turn.answer.trace").doesNotExist());
        verify(answerService).ask("A100 E03？", "a100");
        when(answerService.ask("那怎么办", "a100", "A100 E03？")).thenReturn(result);
        mvc.perform(post(path).session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "conversationId", id, "revision", 2, "question", "那怎么办"))))
                .andExpect(status().isOk());
        verify(answerService).ask("那怎么办", "a100", "A100 E03？");
        when(answerService.ask("A100 E03？", "")).thenReturn(result);
        var live = mvc.perform(post(path).session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of("question","A100 E03？"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.turn.answer.trace.retrievalMs").value(17)).andReturn();
        String adminId = json.readTree(live.getResponse().getContentAsByteArray()).at("/conversation/id").asText();
        mvc.perform(get("/api/conversations/" + adminId).session(admin.cookie))
                .andExpect(jsonPath("$.turns[0].answer.trace").doesNotExist());
        assertThat(json.readValue("{\"answer\":\"old\",\"citations\":[]}", AnswerService.Answer.class)
                .options()).isEmpty();
    }

    private void checkConversationHistory(SessionInfo employee, SessionInfo admin) throws Exception {
        String path = "/api/conversations";
        String question = "A100 报 E03 是什么故障？";
        var citation = new AnswerService.Citation("S1", "doc-id", "chunk-id", "manual.md", "E03", null, 1,
                "a100", "请检查后盖。", false);
        var answer = new AnswerService.Answer("请检查后盖。", List.of(citation));
        when(answerService.ask(question, "a100")).thenReturn(answer);
        var first = mvc.perform(post(path + "/messages").session(employee.cookie)
                        .header(employee.header(), employee.csrf()).contentType(APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("question", question, "product", "A100"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.conversation.revision").value(1))
                .andExpect(jsonPath("$.conversation.title").value(question)).andReturn();
        String conversationId = json.readTree(first.getResponse().getContentAsByteArray()).at("/conversation/id").asText();
        String detail = path + "/" + conversationId;
        checkTickets(employee, admin, conversationId);

        mvc.perform(get(path).session(admin.cookie)).andExpect(jsonPath("$.length()").value(0));
        mvc.perform(get(detail).session(admin.cookie)).andExpect(status().isNotFound());
        String followUp = "那怎么处理？";
        when(answerService.ask(followUp, "a100", question)).thenReturn(answer);
        String followUpBody = json.writeValueAsString(Map.of(
                "conversationId", conversationId, "revision", 1, "question", followUp));
        mvc.perform(post(path + "/messages").session(admin.cookie).header(admin.header(), admin.csrf())
                .contentType(APPLICATION_JSON).content(followUpBody)).andExpect(status().isNotFound());
        mvc.perform(post(path + "/messages").session(employee.cookie)
                .contentType(APPLICATION_JSON).content(followUpBody)).andExpect(status().isForbidden());
        mvc.perform(post(path + "/messages").session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(followUpBody)).andExpect(status().isOk())
                .andExpect(jsonPath("$.conversation.revision").value(2))
                .andExpect(jsonPath("$.turn.product").value("a100"));
        verify(answerService).ask(followUp, "a100", question);
        mvc.perform(post(path + "/messages").session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(followUpBody)).andExpect(status().isConflict());

        mvc.perform(post(path + "/messages").session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content("{\"question\":\"InternalCode\"}"))
                .andExpect(status().isBadRequest());
        mvc.perform(get(path).session(employee.cookie)).andExpect(jsonPath("$.length()").value(1));
        String other = "保修需要什么材料？";
        when(answerService.ask(other, "")).thenReturn(new AnswerService.Answer("需要购买凭证。", List.of()));
        mvc.perform(post(path + "/messages").session(employee.cookie).header(employee.header(), employee.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(Map.of("question", other))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.conversation.revision").value(1));

        var reopened = login(session(null), "employee", "b");
        mvc.perform(get(path).session(reopened.cookie)).andExpect(jsonPath("$.length()").value(2))
                .andExpect(jsonPath("$[0].title").value(other));
        mvc.perform(get(detail).session(reopened.cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.turns.length()").value(2))
                .andExpect(jsonPath("$.turns[0].question").value(question))
                .andExpect(jsonPath("$.turns[0].answer.citations[0].chunkId").value("chunk-id"))
                .andExpect(jsonPath("$.turns[1].question").value(followUp));
    }

    private org.springframework.test.web.servlet.ResultActions ticketPost(SessionInfo session, String path, Object body)
            throws Exception {
        return mvc.perform(post("/api/tickets" + path).session(session.cookie)
                .header(session.header(), session.csrf()).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(body)));
    }

    private void checkTickets(SessionInfo employee, SessionInfo admin, String conversationId) throws Exception {
        var source = Map.of("conversationId", conversationId, "position", 1, "note", "尝试后仍报错");
        ticketPost(admin, "", source).andExpect(status().isNotFound());
        mvc.perform(post("/api/tickets").session(employee.cookie).contentType(APPLICATION_JSON)
                .content(json.writeValueAsString(source))).andExpect(status().isForbidden());
        var created = ticketPost(employee, "", source).andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("OPEN")).andReturn();
        long id = json.readTree(created.getResponse().getContentAsByteArray()).get("id").asLong();
        String path = "/" + id + "/actions";
        ticketPost(employee, "", source).andExpect(status().isConflict());
        var article = Map.of("title", "后盖检查", "product", "A100", "solution", "检查卡扣", "reviewed", true);
        String publish = "/api/admin/tickets/" + id + "/article";
        submit(admin, publish, article).andExpect(status().isConflict());
        checkOperations(employee, admin, conversationId);
        var claim = Map.of("action", "CLAIM", "revision", 1);
        ticketPost(employee, path, claim).andExpect(status().isForbidden());
        ticketPost(admin, path, claim).andExpect(jsonPath("$.assignee").value("admin"));
        ticketPost(admin, path, claim).andExpect(status().isConflict());
        ticketPost(employee, path, Map.of("action","CLOSE","revision",2)).andExpect(status().isConflict());
        ticketPost(admin, path, Map.of("action","RESOLVE","revision",2)).andExpect(status().isBadRequest());
        ticketPost(admin, path, Map.of("action","RESOLVE","revision",2,"note","InternalCode"))
                .andExpect(status().isBadRequest());
        ticketPost(admin, path, Map.of("action","RESOLVE","revision",2,"note","检查卡扣"))
                .andExpect(jsonPath("$.state").value("RESOLVED"));
        ticketPost(admin, path, Map.of("action","CLOSE","revision",3)).andExpect(status().isForbidden());
        ticketPost(employee, path, Map.of("action","REOPEN","revision",3,"note","仍未解决"))
                .andExpect(jsonPath("$.state").value("OPEN")).andExpect(jsonPath("$.assignee").isEmpty());
        ticketPost(admin, path, Map.of("action","CLAIM","revision",4)).andExpect(status().isOk());
        ticketPost(admin, path, Map.of("action","RESOLVE","revision",5,"note","已更换卡扣"))
                .andExpect(status().isOk());
        ticketPost(employee, path, Map.of("action","CLOSE","revision",6))
                .andExpect(jsonPath("$.state").value("CLOSED"));
        ticketPost(admin, path, Map.of("action","CLAIM","revision",7)).andExpect(status().isConflict());
        mvc.perform(get("/api/tickets/" + id).session(employee.cookie))
                .andExpect(jsonPath("$.events.length()").value(7))
                .andExpect(jsonPath("$.answer").value("请检查后盖。"));
        mvc.perform(get("/api/tickets").session(admin.cookie)).andExpect(jsonPath("$[0].owner").value("employee"));
        submit(employee, publish, article).andExpect(status().isForbidden());
        submit(admin, publish, Map.of("title","标题","product","a100","solution","检查")).andExpect(status().isBadRequest());
        var doc = "c".repeat(64);
        when(knowledgeBase.ingest(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.eq("a100"),
                org.mockito.ArgumentMatchers.any(byte[].class), org.mockito.ArgumentMatchers.eq(ChunkStrategy.STRUCTURED)))
                .thenReturn(new KnowledgeBase.ImportResult(doc, 1, false, "structured", 1));
        submit(admin, publish, article).andExpect(status().isOk()).andExpect(jsonPath("$.documentId").value(doc));
        submit(admin, publish, article).andExpect(status().isConflict());
        mvc.perform(get("/api/admin/operations").session(admin.cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.closed").value(1)).andExpect(jsonPath("$.averageSeconds").isNumber())
                .andExpect(jsonPath("$.pending").value(0)).andExpect(jsonPath("$.articles").value(1));
        mvc.perform(get("/api/admin/logs").session(admin.cookie).param("action","TICKET_CLOSE"))
                .andExpect(jsonPath("$[0].actor").value("employee"));
    }

    private org.springframework.test.web.servlet.ResultActions submit(SessionInfo session, String path, Object body)
            throws Exception {
        return mvc.perform(post(path).session(session.cookie).header(session.header(), session.csrf())
                .contentType(APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private void checkOperations(SessionInfo employee, SessionInfo admin, String conversationId) throws Exception {
        String report = "/api/admin/operations";
        String vote = "/api/feedback";
        var down = Map.of("conversationId",conversationId,"position",1,"rating","DOWN","correction","缺少处理步骤");
        mvc.perform(get(report).session(employee.cookie)).andExpect(status().isForbidden());
        submit(admin, vote, down).andExpect(status().isNotFound());
        submit(employee, vote, Map.of("conversationId",conversationId,"position",1,"rating","DOWN",
                "correction","InternalCode")).andExpect(status().isBadRequest());
        submit(employee, vote, down).andExpect(status().isNoContent());
        submit(employee, vote, down).andExpect(status().isNoContent());
        mvc.perform(get("/api/conversations/" + conversationId).session(employee.cookie))
                .andExpect(jsonPath("$.turns[0].rating").value("DOWN"));
        mvc.perform(get(report).session(admin.cookie)).andExpect(status().isOk())
                .andExpect(jsonPath("$.down").value(1)).andExpect(jsonPath("$.pending").value(1))
                .andExpect(jsonPath("$.cited").value(1)).andExpect(jsonPath("$.faults[0].name").value("A100 · E03"))
                .andExpect(jsonPath("$.reviews[0].correction").value("缺少处理步骤"));
        submit(employee, vote, Map.of("conversationId",conversationId,"position",1,"rating","UP"))
                .andExpect(status().isNoContent());
        mvc.perform(get(report).session(admin.cookie)).andExpect(jsonPath("$.down").value(0))
                .andExpect(jsonPath("$.up").value(1)).andExpect(jsonPath("$.reviews.length()").value(0));
        submit(employee, vote, Map.of("conversationId",conversationId,"position",1,"rating","CLEAR"))
                .andExpect(status().isNoContent());
        mvc.perform(get(report).session(admin.cookie)).andExpect(jsonPath("$.up").value(0));
    }

    private SessionInfo login(SessionInfo guest, String username, String password) throws Exception {
        var result = mvc.perform(post("/login").session(guest.cookie).header(guest.header(), guest.csrf())
                .param("username", username).param("password", password)).andExpect(status().isNoContent()).andReturn();
        return session((MockHttpSession) result.getRequest().getSession(false));
    }

    private SessionInfo session(MockHttpSession existing) throws Exception {
        var request = get("/api/session");
        if (existing != null) request.session(existing);
        MvcResult result = mvc.perform(request).andExpect(status().isOk()).andReturn();
        return new SessionInfo((MockHttpSession) result.getRequest().getSession(false),
                json.readTree(result.getResponse().getContentAsByteArray()));
    }

    private record SessionInfo(MockHttpSession cookie, JsonNode info) {
        String header() { return info.path("csrfHeader").asText(); }
        String csrf() { return info.path("csrfToken").asText(); }
    }
}
