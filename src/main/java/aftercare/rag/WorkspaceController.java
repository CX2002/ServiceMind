package aftercare.rag;

import java.security.Principal;
import java.util.List;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
class WorkspaceController {
    private final WorkspaceStore store;

    WorkspaceController(WorkspaceStore store) {
        this.store = store;
    }

    record Session(String username, boolean admin, boolean setupRequired, String csrfHeader, String csrfToken) {}
    record AccountInput(String username, String password, String role, Boolean enabled) {}
    record TermInput(String term) {}
    record TopicInput(String question, Integer position) {}

    @GetMapping("/session")
    ResponseEntity<Session> session(CsrfToken csrf, Authentication auth) {
        boolean admin = auth != null && auth.getAuthorities().stream()
                .anyMatch(authority -> authority.getAuthority().equals("ROLE_ADMIN"));
        var info = new Session(auth == null ? null : auth.getName(), admin, auth == null && store.needsSetup(),
                csrf.getHeaderName(), csrf.getToken());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(info);
    }

    @PostMapping("/setup")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void setup(@RequestBody AccountInput input) {
        store.bootstrap(input.username(), input.password());
    }

    @GetMapping("/admin/users")
    List<WorkspaceStore.Account> users() {
        return store.accounts();
    }

    @PostMapping("/admin/users")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createUser(@RequestBody AccountInput input, Principal actor) {
        store.createAccount(input.username(), input.password(), input.role(), actor.getName(), "CREATE_USER");
    }

    @PutMapping("/admin/users/{username}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateUser(@PathVariable String username, @RequestBody AccountInput input, Principal actor) {
        store.updateAccount(username, input.role(), input.enabled(), input.password(), actor.getName());
    }

    @GetMapping("/admin/terms")
    List<WorkspaceStore.Term> terms() {
        return store.terms();
    }

    @PostMapping("/admin/terms")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createTerm(@RequestBody TermInput input, Principal actor) {
        store.saveTerm(null, input.term(), actor.getName());
    }

    @PutMapping("/admin/terms/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateTerm(@PathVariable long id, @RequestBody TermInput input, Principal actor) {
        store.saveTerm(id, input.term(), actor.getName());
    }

    @DeleteMapping("/admin/terms/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteTerm(@PathVariable long id, Principal actor) {
        store.deleteTerm(id, actor.getName());
    }

    @GetMapping("/hot-topics")
    List<WorkspaceStore.Topic> hotTopics() {
        return store.visibleTopics();
    }

    @GetMapping("/admin/topics")
    List<WorkspaceStore.Topic> topics() {
        return store.topics();
    }

    @PostMapping("/admin/topics")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void createTopic(@RequestBody TopicInput input, Principal actor) {
        store.saveTopic(null, input.question(), input.position(), actor.getName());
    }

    @PutMapping("/admin/topics/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void updateTopic(@PathVariable long id, @RequestBody TopicInput input, Principal actor) {
        store.saveTopic(id, input.question(), input.position(), actor.getName());
    }

    @DeleteMapping("/admin/topics/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void deleteTopic(@PathVariable long id, Principal actor) {
        store.deleteTopic(id, actor.getName());
    }

    @GetMapping("/admin/logs")
    List<WorkspaceStore.Audit> logs(@RequestParam(defaultValue = "9223372036854775807") long before,
            @RequestParam(defaultValue = "") String action, @RequestParam(defaultValue = "") String actor,
            @RequestParam(required = false) Boolean success) {
        return store.logs(before, action, actor, success);
    }
}
