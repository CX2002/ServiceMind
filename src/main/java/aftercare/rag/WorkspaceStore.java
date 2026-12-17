package aftercare.rag;

import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import static org.springframework.http.HttpStatus.BAD_REQUEST;
import static org.springframework.http.HttpStatus.CONFLICT;
import static org.springframework.http.HttpStatus.NOT_FOUND;

@Service
class WorkspaceStore implements UserDetailsService {
    private final JdbcTemplate db;
    private final TransactionTemplate transactions;
    private final PasswordEncoder passwords;

    WorkspaceStore(JdbcTemplate db, TransactionTemplate transactions, PasswordEncoder passwords) {
        this.db = db;
        this.transactions = transactions;
        this.passwords = passwords;
    }

    record Library(long id, String name, List<String> documents) {}

    List<Library> libraries() {
        return db.query("SELECT id, name FROM knowledge_library ORDER BY id", (rs, n) ->
                new Library(rs.getLong(1), rs.getString(2), members(rs.getLong(1))));
    }

    private List<String> members(long id) {
        return db.queryForList("SELECT document_id FROM library_document WHERE library_id = ? ORDER BY document_id",
                String.class, id);
    }

    Library library(long id) {
        return db.query("SELECT name FROM knowledge_library WHERE id = ?", (rs, n) ->
                new Library(id, rs.getString(1), members(id)), id).stream().findFirst()
                .orElseThrow(() -> new ResponseStatusException(NOT_FOUND, "知识库不存在，请刷新列表"));
    }

    Library saveLibrary(Long id, String name, List<String> documents, String actor) {
        String title = name == null ? "" : name.strip();
        if (title.isEmpty() || title.length() > 48 || title.equals("全部资料")) {
            throw new IllegalArgumentException("请输入 1 至 48 个字符的知识库名称，不能使用“全部资料”");
        }
        try {
            return transactions.execute(tx -> {
                long key;
                if (id == null) {
                    db.update("INSERT INTO knowledge_library(name) VALUES (?)", title);
                    key = db.queryForObject("SELECT id FROM knowledge_library WHERE name = ?", Long.class, title);
                } else {
                    key = id;
                    if (db.update("UPDATE knowledge_library SET name = ? WHERE id = ?", title, key) == 0)
                        throw new ResponseStatusException(NOT_FOUND, "知识库不存在");
                    db.update("DELETE FROM library_document WHERE library_id = ?", key);
                }
                for (String doc : documents.stream().distinct().toList()) {
                    db.update("INSERT INTO library_document(library_id, document_id) VALUES (?, ?)", key, doc);
                }
                audit(actor, id == null ? "LIBRARY_CREATE" : "LIBRARY_EDIT", Long.toString(key), true);
                return library(key);
            });
        } catch (DuplicateKeyException e) {
            throw new ResponseStatusException(CONFLICT, "知识库名称已存在");
        }
    }

    void unlinkDocument(String id) {
        transactions.executeWithoutResult(tx -> {
            db.update("DELETE FROM library_document WHERE document_id = ?", id);
            db.update("DELETE FROM ticket_article WHERE document_id = ?", id);
        });
    }

    record Account(String username, String role, boolean enabled) {}
    record Term(long id, String term) {}
    record Topic(long id, String question, int position) {}
    record Audit(long id, OffsetDateTime occurredAt, String actor, String action, String target, boolean success) {}

    static final class AccountPrincipal extends User {
        final int revision;

        AccountPrincipal(String username, String hash, String role, boolean enabled, int revision) {
            super(username, hash, enabled, true, true, true,
                    org.springframework.security.core.authority.AuthorityUtils.createAuthorityList("ROLE_" + role));
            this.revision = revision;
        }
    }

    @Override
    public AccountPrincipal loadUserByUsername(String username) {
        return db.query("""
                SELECT username, password_hash, role, enabled, revision FROM workspace_account WHERE username = ?
                """, (rs, row) -> new AccountPrincipal(rs.getString(1), rs.getString(2), rs.getString(3),
                rs.getBoolean(4), rs.getInt(5)), loginName(username)).stream().findFirst()
                .orElseThrow(() -> new UsernameNotFoundException("账号不存在"));
    }

    boolean current(AccountPrincipal account) {
        return db.queryForObject("""
                SELECT COUNT(*) FROM workspace_account WHERE username = ? AND enabled = TRUE AND revision = ?
                """, Integer.class, account.getUsername(), account.revision) == 1;
    }

    boolean needsSetup() {
        return db.queryForObject("SELECT COUNT(*) FROM workspace_account", Integer.class) == 0;
    }

    synchronized void bootstrap(String username, String password) {
        if (!needsSetup()) {
            throw new ResponseStatusException(CONFLICT, "工作台已初始化，请直接登录");
        }
        createAccount(username, password, "ADMIN", loginName(username), "BOOTSTRAP");
    }

    List<Account> accounts() {
        return db.query("SELECT username, role, enabled FROM workspace_account ORDER BY username",
                (rs, row) -> new Account(rs.getString(1), rs.getString(2), rs.getBoolean(3)));
    }

    void createAccount(String username, String password, String role, String actor, String action) {
        String name = requireName(username);
        String grant = requireRole(role);
        String hash = hash(password);
        try {
            transactions.executeWithoutResult(status -> {
                db.update("INSERT INTO workspace_account VALUES (?, ?, ?, TRUE, 0)", name, hash, grant);
                audit(actor, action, name, true);
            });
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "该账号已存在");
        }
    }

    synchronized void updateAccount(String username, String role, Boolean enabled, String password, String actor) {
        String name = requireName(username);
        String grant = requireRole(role);
        if (enabled == null) {
            throw bad("请选择账号状态");
        }
        if (name.equals(actor) && (!enabled || !grant.equals("ADMIN"))) {
            throw bad("不能停用自己的账号或移除自己的管理员权限");
        }
        String hash = password == null || password.isEmpty() ? null : hash(password);
        transactions.executeWithoutResult(status -> {
            int changed = db.update("""
                    UPDATE workspace_account SET role = ?, enabled = ?,
                    password_hash = COALESCE(?, password_hash), revision = revision + 1
                    WHERE username = ?
                    """, grant, enabled, hash, name);
            requireRow(changed);
            audit(actor, "UPDATE_USER", name, true);
        });
    }

    List<Term> terms() {
        return db.query("SELECT id, term FROM sensitive_word ORDER BY id DESC",
                (rs, row) -> new Term(rs.getLong(1), rs.getString(2)));
    }

    void saveTerm(Long id, String term, String actor) {
        String value = requireText(term, 120, "敏感词");
        String key = normalize(value);
        if (key.isBlank() || key.length() > 512) {
            throw bad("敏感词规范化后为空或过长");
        }
        try {
            transactions.executeWithoutResult(status -> {
                if (id == null) {
                    db.update("INSERT INTO sensitive_word(term, normalized_term) VALUES (?, ?)", value, key);
                } else {
                    requireRow(db.update("UPDATE sensitive_word SET term = ?, normalized_term = ? WHERE id = ?",
                            value, key, id));
                }
                audit(actor, id == null ? "ADD_TERM" : "UPDATE_TERM", id == null ? "" : id.toString(), true);
            });
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "该敏感词已存在");
        }
    }

    void deleteTerm(long id, String actor) {
        transactions.executeWithoutResult(status -> {
            requireRow(db.update("DELETE FROM sensitive_word WHERE id = ?", id));
            audit(actor, "DELETE_TERM", Long.toString(id), true);
        });
    }

    boolean blocked(String... texts) {
        return blocked(normalizedTerms(), texts);
    }

    private List<String> normalizedTerms() {
        return db.queryForList("SELECT normalized_term FROM sensitive_word", String.class);
    }

    private static boolean blocked(List<String> terms, String... texts) {
        for (String text : texts) {
            if (text != null && terms.stream().anyMatch(normalize(text)::contains)) {
                return true;
            }
        }
        return false;
    }

    List<Topic> topics() {
        return db.query("SELECT id, question, position FROM hot_topic ORDER BY position, id",
                (rs, row) -> new Topic(rs.getLong(1), rs.getString(2), rs.getInt(3)));
    }

    List<Topic> visibleTopics() {
        var terms = normalizedTerms();
        return topics().stream().filter(topic -> !blocked(terms, topic.question())).limit(12).toList();
    }

    void saveTopic(Long id, String question, Integer position, String actor) {
        String value = requireText(question, 200, "热词或常见问题");
        if (position == null || position < 0 || position > 999) {
            throw bad("排序值应在 0 至 999 之间");
        }
        try {
            transactions.executeWithoutResult(status -> {
                if (id == null) {
                    db.update("INSERT INTO hot_topic(question, position) VALUES (?, ?)", value, position);
                } else {
                    requireRow(db.update("UPDATE hot_topic SET question = ?, position = ? WHERE id = ?",
                            value, position, id));
                }
                audit(actor, id == null ? "ADD_TOPIC" : "UPDATE_TOPIC", id == null ? "" : id.toString(), true);
            });
        } catch (DuplicateKeyException ex) {
            throw new ResponseStatusException(CONFLICT, "该热词已存在");
        }
    }

    void deleteTopic(long id, String actor) {
        transactions.executeWithoutResult(status -> {
            requireRow(db.update("DELETE FROM hot_topic WHERE id = ?", id));
            audit(actor, "DELETE_TOPIC", Long.toString(id), true);
        });
    }

    void audit(String actor, String action, String target, boolean success) {
        String candidate = loginName(actor);
        String name = candidate.matches("[a-z0-9._-]{1,40}") ? candidate : "未知";
        db.update("INSERT INTO workspace_audit(actor, action, target, success) VALUES (?, ?, ?, ?)",
                name, action, target, success);
    }

    List<Audit> logs(long before, String action, String actor, Boolean success) {
        String username = loginName(actor);
        return db.query("""
                SELECT id, occurred_at, actor, action, target, success FROM workspace_audit
                WHERE id < ? AND (? = '' OR action = ?) AND (? = '' OR actor = ?)
                  AND (? IS NULL OR success = ?) ORDER BY id DESC LIMIT 50
                """, (rs, row) -> new Audit(rs.getLong(1), rs.getObject(2, OffsetDateTime.class),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getBoolean(6)),
                before, action, action, username, username, success, success);
    }

    private String hash(String password) {
        if (password == null || password.isEmpty()) {
            throw bad("请输入密码");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > 72) {
            throw bad("密码的 UTF-8 编码不能超过 72 字节");
        }
        return passwords.encode(password);
    }

    static String loginName(String text) {
        return text == null ? "" : text.strip().toLowerCase(Locale.ROOT);
    }

    private static String requireName(String input) {
        String name = loginName(input);
        if (!name.matches("[a-z0-9._-]{3,40}")) {
            throw bad("账号须为 3 至 40 位字母、数字、点、下划线或连字符");
        }
        return name;
    }

    private static String requireRole(String role) {
        if (!"ADMIN".equals(role) && !"USER".equals(role)) {
            throw bad("请选择账号角色");
        }
        return role;
    }

    private static String requireText(String value, int limit, String label) {
        if (value == null || value.isBlank() || value.strip().length() > limit
                || value.chars().anyMatch(Character::isISOControl)) {
            throw bad(label + "不能为空、不能包含控制字符，且最多 " + limit + " 字符");
        }
        return value.strip();
    }

    private static String normalize(String value) {
        return Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toLowerCase(Locale.ROOT);
    }

    private static void requireRow(int count) {
        if (count == 0) {
            throw new ResponseStatusException(NOT_FOUND, "记录不存在");
        }
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(BAD_REQUEST, message);
    }
}
