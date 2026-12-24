package schemaguard.parser;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 키워드에 오타가 난 마이그레이션은 조용히 통과하면 안 된다.
 *
 * 자주 쓰는 구문의 키워드마다 한 글자 오타를 모두 넣어 본다. 결과는 둘 중 하나여야 한다.
 *   읽지 못한 구문으로 막는다 (종료 코드 3)
 *   오타가 없을 때와 같은 변경으로 잡는다 (예: VARCAHR 는 타입 이름이라 변경 대상은 그대로다)
 */
class KeywordTypoTest {

    private static final String HISTORY = """
            CREATE TABLE users (id BIGINT PRIMARY KEY, email VARCHAR(100), nickname VARCHAR(30), age INT,
                CONSTRAINT uq_users_nickname UNIQUE (nickname));
            CREATE TABLE posts (id BIGINT PRIMARY KEY, author_id BIGINT,
                CONSTRAINT fk_post_author FOREIGN KEY (author_id) REFERENCES users(id));
            CREATE UNIQUE INDEX uq_users_email ON users (email);
            """;

    /** 대문자는 키워드(오타를 넣는 대상), 소문자는 이름이다. */
    private static final List<String> STATEMENTS = List.of(
            "ALTER TABLE users DROP COLUMN email",
            "ALTER TABLE users DROP email",
            "ALTER TABLE users RENAME COLUMN email TO mail",
            "ALTER TABLE users CHANGE COLUMN email mail VARCHAR(100)",
            "ALTER TABLE users MODIFY COLUMN email VARCHAR(10)",
            "ALTER TABLE users MODIFY COLUMN email VARCHAR(100) NOT NULL",
            "ALTER TABLE users ALTER COLUMN email SET NOT NULL",
            "ALTER TABLE users ALTER COLUMN age TYPE VARCHAR(10)",
            "ALTER TABLE users ALTER COLUMN age SET DATA TYPE VARCHAR(10)",
            "ALTER TABLE users ADD COLUMN level INT NOT NULL",
            "ALTER TABLE users ADD UNIQUE (email)",
            "ALTER TABLE users ADD CONSTRAINT uq_e UNIQUE (email)",
            "ALTER TABLE users ADD UNIQUE INDEX uq_e (email)",
            "ALTER TABLE posts ADD CONSTRAINT fk_a FOREIGN KEY (author_id) REFERENCES users(id) ON DELETE CASCADE",
            "ALTER TABLE posts DROP FOREIGN KEY fk_post_author",
            "ALTER TABLE users DROP INDEX uq_users_email",
            "ALTER TABLE users DROP KEY uq_users_email",
            "ALTER TABLE users DROP CONSTRAINT uq_users_nickname",
            "ALTER TABLE users DROP PRIMARY KEY",
            "ALTER TABLE users RENAME TO members",
            "RENAME TABLE users TO members",
            "DROP TABLE users",
            "DROP TABLE IF EXISTS users",
            "DROP VIEW user_summary",
            "DROP INDEX uq_users_email ON users",
            "CREATE UNIQUE INDEX uq_e ON users (email)");

    private static final String UNREAD = "읽지 못함";

    @Test
    void oneLetterTypoInAKeywordNeverPassesSilently() {
        assertNoneMissed(STATEMENTS);
    }

    @Test
    void oneLetterTypoIsCaughtWithQuotedNamesToo() {
        // JSQLParser 는 백틱이 있으면 같은 오타도 다르게 읽는다. DROP INDEX i ON `t` 는 오타가 없어도 읽지 못해 이미 막힌다.
        assertNoneMissed(STATEMENTS.stream()
                .filter(s -> !s.startsWith("DROP INDEX"))
                .map(s -> s.replaceAll("\\b([a-z][a-z_]*)\\b", "`$1`"))
                .toList());
    }

    private static void assertNoneMissed(List<String> statements) {
        List<String> missed = new ArrayList<>();
        int total = 0;
        for (String sql : statements) {
            String expected = verdict(sql);
            assertNotEquals(UNREAD, expected, sql);
            Matcher keyword = Pattern.compile("\\b[A-Z]{2,}\\b").matcher(sql);
            while (keyword.find()) {
                for (String typo : typos(keyword.group())) {
                    String mistyped = sql.substring(0, keyword.start()) + typo + sql.substring(keyword.end());
                    String actual = verdict(mistyped);
                    total++;
                    if (!actual.equals(UNREAD) && !actual.equals(expected)) missed.add(mistyped + " → " + actual);
                }
            }
        }
        assertTrue(total > 2000, "오타 " + total + "개");
        assertTrue(missed.isEmpty(), "오타 " + total + "개 중 " + missed.size() + "개를 놓침: " + missed);
    }

    private static String verdict(String sql) {
        IndexCatalog catalog = new IndexCatalog();
        catalog.applyAll(HISTORY);
        SqlMigrationParser.ParseResult r = new SqlMigrationParser(catalog).parseSQL(sql + ";");
        if (r.hasFailures()) return UNREAD;
        return r.changes().stream()
                .map(c -> c.getChangeType() + " " + c.getTableName() + "." + c.getColumnName() + " → " + c.getNewName())
                .collect(Collectors.joining(", "));
    }

    /** 한 글자 오타: 옆 글자와 바꿈, 빠뜨림, 두 번 침, 옆 키를 누름 */
    private static Set<String> typos(String word) {
        Set<String> out = new LinkedHashSet<>();
        for (int i = 0; i < word.length(); i++) {
            String before = word.substring(0, i), after = word.substring(i + 1);
            char c = word.charAt(i);
            if (!after.isEmpty()) out.add(before + after.charAt(0) + c + after.substring(1));
            out.add(before + after);
            out.add(before + c + c + after);
            out.add(before + nextKey(c) + after);
        }
        out.remove(word);
        return out;
    }

    private static char nextKey(char c) {
        for (String row : List.of("QWERTYUIOP", "ASDFGHJKL", "ZXCVBNM")) {
            int i = row.indexOf(c);
            if (i >= 0) return row.charAt(i + 1 < row.length() ? i + 1 : i - 1);
        }
        throw new IllegalArgumentException("not a letter: " + c);
    }
}
