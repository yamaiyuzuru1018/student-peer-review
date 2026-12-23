package demo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

@SpringBootApplication
@RestController
@RequestMapping("/api")
public class PeerReviewApplication {
    private static final Map<String, List<String>> FIELDS = Map.of(
        "courses", List.of("classroom", "title", "teacher"),
        "assignments", List.of("course_id", "title", "content"),
        "submissions", List.of("assignment_id", "student", "content"),
        "reviews", List.of("submission_id", "reviewer", "score", "feedback", "mistake"),
        "grades", List.of("course_id", "student", "score"),
        "posts", List.of("author", "title", "content"),
        "replies", List.of("post_id", "author", "content"),
        "questions", List.of("course_id", "student", "content")
    );
    private static final List<String> EDITABLE = List.of("courses", "assignments", "grades");
    private final JdbcTemplate db;

    public PeerReviewApplication(JdbcTemplate db) { this.db = db; }
    public static void main(String[] args) { SpringApplication.run(PeerReviewApplication.class, args); }

    @GetMapping("/{module}")
    List<Map<String, Object>> list(@PathVariable String module) {
        fields(module);
        if (module.equals("grades")) {
            return db.queryForList("""
                SELECT g.*, (SELECT AVG(r.score) FROM reviews r JOIN submissions s ON r.submission_id=s.id
                  JOIN assignments a ON a.id=s.assignment_id WHERE a.course_id=g.course_id AND s.student=g.student)
                  AS peer_average FROM grades g ORDER BY g.id DESC
                """);
        }
        return db.queryForList("SELECT * FROM " + module + " ORDER BY id DESC");
    }

    @PostMapping("/{module}")
    @ResponseStatus(HttpStatus.CREATED)
    void create(@PathVariable String module, @RequestBody Map<String, Object> input) {
        var columns = fields(module);
        var values = values(columns, input);
        if (module.equals("reviews")) {
            String student = (String) row("SELECT student FROM submissions WHERE id=?", (Long) values.get(0)).get("student");
            if (student.equalsIgnoreCase((String) values.get(1))) throw issue(HttpStatus.CONFLICT, "不能互评自己的答卷");
        }
        String markers = String.join(",", Collections.nCopies(columns.size(), "?"));
        db.update("INSERT INTO " + module + " (" + String.join(",", columns) + ") VALUES (" + markers + ")", values.toArray());
    }

    @PutMapping("/{module}/{id}")
    void edit(@PathVariable String module, @PathVariable long id, @RequestBody Map<String, Object> input) {
        var columns = editable(module);
        var args = values(columns, input);
        args.add(id);
        String assignments = String.join(",", columns.stream().map(column -> column + "=?").toList());
        affected(db.update("UPDATE " + module + " SET " + assignments + " WHERE id=?", args.toArray()));
    }

    @DeleteMapping("/{module}/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void remove(@PathVariable String module, @PathVariable long id) {
        editable(module);
        affected(db.update("DELETE FROM " + module + " WHERE id=?", id));
    }

    @GetMapping("/mistakes")
    List<Map<String, Object>> mistakes(@RequestParam String student) {
        return db.queryForList("""
            SELECT r.id,r.reviewer,r.mistake,r.resolved,a.title FROM reviews r JOIN submissions s ON s.id=r.submission_id
            JOIN assignments a ON a.id=s.assignment_id WHERE s.student=? AND r.mistake<>'' ORDER BY r.id DESC
            """, required(student, 80));
    }

    record Resolution(String student, Boolean resolved) {}
    @PostMapping("/mistakes/{id}/resolve")
    void resolve(@PathVariable long id, @RequestBody Resolution input) {
        if (input.resolved() == null) throw issue(HttpStatus.BAD_REQUEST, "缺少订正状态");
        affected(db.update("""
            UPDATE reviews SET resolved=? WHERE id=? AND mistake<>'' AND submission_id IN
              (SELECT id FROM submissions WHERE student=?)
            """, input.resolved(), id, required(input.student(), 80)));
    }

    record Answer(String teacher, String answer) {}
    @PostMapping("/questions/{id}/answer")
    void answer(@PathVariable long id, @RequestBody Answer input) {
        var current = row("SELECT c.teacher FROM questions q JOIN courses c ON q.course_id=c.id WHERE q.id=?", id);
        if (!required(input.teacher(), 80).equals(current.get("teacher"))) {
            throw issue(HttpStatus.FORBIDDEN, "请切换到该课程登记的教师昵称");
        }
        affected(db.update("UPDATE questions SET answer=? WHERE id=?", required(input.answer(), 3000), id));
    }

    private List<String> fields(String module) {
        var columns = FIELDS.get(module);
        if (columns == null) throw issue(HttpStatus.NOT_FOUND, "模块不存在");
        return columns;
    }

    private List<String> editable(String module) {
        if (!EDITABLE.contains(module)) throw issue(HttpStatus.METHOD_NOT_ALLOWED, "当前模块保留历史记录");
        return fields(module);
    }

    private ArrayList<Object> values(List<String> columns, Map<String, Object> input) {
        var result = new ArrayList<Object>();
        for (String field : columns) {
            Object value = input.get(field);
            if (field.endsWith("_id") || field.equals("score")) {
                try {
                    long number = Long.parseLong(String.valueOf(value));
                    if (field.equals("score") ? number >= 0 && number <= 100 : number > 0) {
                        result.add(number); continue;
                    }
                } catch (NumberFormatException ignored) {}
                throw issue(HttpStatus.BAD_REQUEST, field.equals("score") ? "分数须为 0 至 100 的整数" : "请选择有效的关联记录");
            }
            if (field.equals("mistake") && (value == null || value instanceof String text && text.isBlank())) {
                result.add(""); continue;
            }
            int limit = switch (field) {
                case "student", "teacher", "author", "reviewer" -> 80;
                case "classroom" -> 100;
                case "title" -> 150;
                default -> 3000;
            };
            result.add(required(value, limit));
        }
        return result;
    }

    private String required(Object value, int limit) {
        if (value instanceof String text && !text.isBlank() && text.strip().length() <= limit) return text.strip();
        throw issue(HttpStatus.BAD_REQUEST, "请输入 1 至 " + limit + " 字符");
    }

    private Map<String, Object> row(String sql, long id) {
        var result = db.queryForList(sql, id);
        affected(result.size());
        return result.get(0);
    }

    private void affected(int count) {
        if (count == 0) throw issue(HttpStatus.NOT_FOUND, "记录不存在或不属于当前昵称");
    }

    private ResponseStatusException issue(HttpStatus status, String message) { return new ResponseStatusException(status, message); }
    @ExceptionHandler(ResponseStatusException.class)
    ResponseEntity<Map<String, String>> error(ResponseStatusException failure) {
        return ResponseEntity.status(failure.getStatusCode()).body(Map.of("error", failure.getReason()));
    }
    @ExceptionHandler(DataIntegrityViolationException.class)
    @ResponseStatus(HttpStatus.CONFLICT)
    Map<String, String> conflict() { return Map.of("error", "记录重复、关联资料不存在，或当前资料仍被引用"); }
}
