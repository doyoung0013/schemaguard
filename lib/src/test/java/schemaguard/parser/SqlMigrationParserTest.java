package schemaguard.parser;

import org.junit.jupiter.api.Test;
import schemaguard.model.ChangeType;
import schemaguard.model.SchemaChange;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SqlMigrationParserTest {

    private final SqlMigrationParser parser = new SqlMigrationParser();

    private static long count(List<SchemaChange> changes, ChangeType type) {
        return changes.stream().filter(c -> c.getChangeType() == type).count();
    }

    @Test
    void oneBadStatementDoesNotHideTheOthers() {
        StringBuilder sql = new StringBuilder();
        for (int i = 1; i <= 9; i++) {
            sql.append("ALTER TABLE users DROP COLUMN col").append(i).append(";\n");
        }
        sql.append("THIS IS NOT VALID SQL;\n");   // 10번째 줄

        SqlMigrationParser.ParseResult r = parser.parseSQL(sql.toString());

        assertEquals(10, r.totalStatements());
        assertEquals(9, count(r.changes(), ChangeType.DROP_COLUMN));
        assertEquals(1, r.failures().size());
        assertEquals(10, r.failures().get(0).line());
        assertTrue(r.hasFailures());
    }

    @Test
    void backtickedDropForeignKeyNoLongerSwallowsDropColumn() {
        String sql = """
                ALTER TABLE users DROP COLUMN email;
                ALTER TABLE `posts` DROP FOREIGN KEY `fk_post_author`;
                ALTER TABLE users DROP COLUMN nickname;
                """;

        SqlMigrationParser.ParseResult r = parser.parseSQL(sql);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertEquals(2, count(r.changes(), ChangeType.DROP_COLUMN));
        SchemaChange fk = r.changes().stream()
                .filter(c -> c.getChangeType() == ChangeType.DROP_FOREIGN_KEY)
                .findFirst().orElseThrow();
        assertEquals("posts", fk.getTableName());
        assertEquals("fk_post_author", fk.getFkName());
    }

    @Test
    void quotedIdentifiersAreNormalizedForGraphMatching() {
        SqlMigrationParser.ParseResult r =
                parser.parseSQL("ALTER TABLE `mydb`.`users` DROP COLUMN `email`;");

        assertFalse(r.hasFailures());
        SchemaChange c = r.changes().get(0);
        assertEquals("users", c.getTableName());
        assertEquals("email", c.getColumnName());
    }

    @Test
    void addForeignKeyWithOnDeleteClauseParses() {
        SqlMigrationParser.ParseResult r = parser.parseSQL(
                "ALTER TABLE posts ADD CONSTRAINT fk_author FOREIGN KEY (author_id) "
                        + "REFERENCES users(id) ON DELETE CASCADE ON UPDATE NO ACTION;");

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        SchemaChange c = r.changes().get(0);
        assertEquals(ChangeType.ADD_FOREIGN_KEY, c.getChangeType());
        assertEquals("author_id", c.getColumnName());
        assertEquals("users", c.getReferencedTable());
    }

    @Test
    void dropAndAddForeignKeyOnSameTableBecomesModify() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE posts DROP FOREIGN KEY fk_author;
                ALTER TABLE posts ADD CONSTRAINT fk_author FOREIGN KEY (author_id) REFERENCES members(id);
                """);

        assertEquals(1, r.changes().size());
        assertEquals(ChangeType.MODIFY_FK_REFERENCE, r.changes().get(0).getChangeType());
        assertEquals("members", r.changes().get(0).getReferencedTable());
    }

    @Test
    void semicolonsInsideStringsAndCommentsDoNotSplitStatements() {
        String sql = """
                -- remove email; it is no longer used
                /* multi-line
                   comment; still a comment */
                UPDATE users SET bio = 'a;b' WHERE id = 1;
                ALTER TABLE users DROP COLUMN email;
                """;

        SqlMigrationParser.ParseResult r = parser.parseSQL(sql);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertEquals(2, r.totalStatements());
        assertEquals(1, count(r.changes(), ChangeType.DROP_COLUMN));
    }

    @Test
    void alterClauseUnknownToJsqlParserIsReportedAsFailure() {
        // JSQLParser는 이 구문을 예외 없이 Alter(UNSPECIFIC)로 돌려준다.
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE users DROP COLUMN email;
                ALTER TABLE users FROBNICATE email;
                """);

        assertEquals(1, count(r.changes(), ChangeType.DROP_COLUMN));
        assertEquals(1, r.failures().size());
        assertEquals(2, r.failures().get(0).line());
    }

    @Test
    void renameTableIsDetectedInBothSyntaxes() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE `users` RENAME TO `members`;
                RENAME TABLE posts TO articles, comments TO replies;
                """);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertEquals(3, count(r.changes(), ChangeType.RENAME_TABLE));
        SchemaChange first = r.changes().get(0);
        assertEquals("users", first.getTableName());
        assertEquals("members", first.getNewName());
        assertTrue(r.changes().stream().anyMatch(c ->
                c.getTableName().equals("comments") && c.getNewName().equals("replies")));
    }

    @Test
    void changeColumnToANewNameIsARenameAndATypeChange() {
        // 전에는 새 이름(mail)의 타입 변경으로만 읽었다. 코드에는 옛 이름만 있으니 영향 API 0개로 통과했다.
        for (String sql : new String[]{
                "ALTER TABLE users CHANGE COLUMN email mail VARCHAR(100) NOT NULL AFTER id;",
                "ALTER TABLE `users` CHANGE `email` `mail` VARCHAR(100) NOT NULL;"}) {
            SqlMigrationParser.ParseResult r = parser.parseSQL(sql);

            assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
            assertEquals(2, r.changes().size(), () -> r.changes().toString());
            SchemaChange rename = r.changes().get(0);
            assertEquals(ChangeType.RENAME_COLUMN, rename.getChangeType());
            assertEquals("email", rename.getColumnName());
            assertEquals("mail", rename.getNewName());
            SchemaChange type = r.changes().get(1);
            assertEquals(ChangeType.MODIFY_TYPE, type.getChangeType());
            assertEquals("mail", type.getColumnName());
            assertEquals("VARCHAR(100) NOT NULL", type.getColumnDef().toString());
        }
    }

    @Test
    void changeColumnKeepingTheNameIsOnlyATypeChange() {
        // MySQL 은 컬럼 이름의 대소문자를 구분하지 않는다. email → Email 은 이름 변경이 아니다.
        for (String sql : new String[]{
                "ALTER TABLE users CHANGE COLUMN email email VARCHAR(50);",
                "ALTER TABLE users CHANGE email Email VARCHAR(50);"}) {
            SqlMigrationParser.ParseResult r = parser.parseSQL(sql);

            assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
            assertEquals(1, r.changes().size(), () -> r.changes().toString());
            assertEquals(ChangeType.MODIFY_TYPE, r.changes().get(0).getChangeType());
            assertEquals("email", r.changes().get(0).getColumnName());
        }
    }

    @Test
    void alterColumnSetNotNullAndTypeChangeAreDetected() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE users ALTER COLUMN email SET NOT NULL;
                ALTER TABLE users ALTER COLUMN age TYPE BIGINT;
                ALTER TABLE users ALTER COLUMN bio DROP NOT NULL;
                ALTER TABLE users ALTER COLUMN bio SET DEFAULT 'x';
                """);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertEquals(2, r.changes().size());   // DROP NOT NULL / SET DEFAULT는 위험 없음 → 무시
        SchemaChange notNull = r.changes().get(0);
        assertEquals(ChangeType.ADD_NOT_NULL, notNull.getChangeType());
        assertEquals("email", notNull.getColumnName());
        SchemaChange type = r.changes().get(1);
        assertEquals(ChangeType.MODIFY_TYPE, type.getChangeType());
        assertEquals("age", type.getColumnName());
    }

    // ── JSQLParser 가 예외 없이 잘못 읽는 구문 ──────────────────────────────────
    // 전에는 "변경 없음"이나 엉뚱한 대상의 변경이 되어 종료 코드 0으로 통과했다. 한 글자 오타 전체는 KeywordTypoTest 가 본다.

    private String failureOf(String sql) {
        SqlMigrationParser.ParseResult r = parser.parseSQL(sql + ";");
        assertEquals(1, r.failures().size(), () -> "통과하면 안 됨: " + sql + " → " + r.changes());
        assertTrue(r.changes().isEmpty(), () -> r.changes().toString());
        return r.failures().get(0).reason();
    }

    @Test
    void misspelledTableKeywordIsReportedWithItsLine() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE users DROP COLUMN nickname;
                ALTER TABEL users DROP COLUMN email;
                """);

        assertEquals(1, count(r.changes(), ChangeType.DROP_COLUMN));
        assertEquals(1, r.failures().size());
        assertEquals(2, r.failures().get(0).line());
    }

    @Test
    void misspelledKeywordIsNotReadAsAnotherTarget() {
        // 예외가 없으면 순서대로 "if 테이블 삭제", "COLUM 컬럼의 타입 변경", "COLUM → email 이름 변경"이 된다.
        assertTrue(failureOf("DROP TABLE IF EXIST users").contains("EXIST users"));
        assertTrue(failureOf("ALTER TABLE users MODIFY COLUM email VARCHAR(10)").contains("read as column \"COLUM\""));
        failureOf("ALTER TABLE users CHANGE COLUM email mail VARCHAR(100)");
        failureOf("ALTER TABLE users ALTER COLUM age TYPE BIGINT");
        failureOf("ALTER TABLE users ALTER COLUMN age TYP BIGINT");
        failureOf("ALTER TABLE users ALTER COLUMN email SET NOT NUL");
        failureOf("ALTER TABLE users ADD COLUMN level INT NTO NULL");
        failureOf("ALTER TABLE users ADD CONSTRANT uq_email UNIQUE (email)");
        failureOf("ALTER TABLE users ADD INDX idx_bio (bio)");
        failureOf("ALTER TABLE `users` ADD INDX `idx_bio` (`bio`)");
        failureOf("CREATE UNIQE INDEX uq_email ON users (email)");
    }

    @Test
    void correctSyntaxJsqlParserDoesNotKnowIsReportedToo() {
        failureOf("ALTER IGNORE TABLE users DROP COLUMN email");                                  // MariaDB
        failureOf("IF EXISTS (SELECT 1 FROM users) ALTER TABLE users DROP COLUMN email");         // SQL Server
        failureOf("ALTER SCHEMA public RENAME TO app");                                           // PostgreSQL
        failureOf("CREATE TRIGGER t BEFORE INSERT ON users FOR EACH ROW SET NEW.bio = ''");       // DROP TRIGGER 와 같이 판단 불가
    }

    @Test
    void harmlessSyntaxJsqlParserDoesNotKnowStillPasses() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                CREATE FULLTEXT INDEX ft_title ON posts (title, content(100)) WITH PARSER ngram;
                CREATE DATABASE IF NOT EXISTS `my-app` DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
                ALTER DATABASE app CHARACTER SET = utf8mb4;
                """);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertTrue(r.changes().isEmpty());
    }

    @Test
    void harmlessSyntaxDoesNotHideAStatementGluedToIt() {
        // ';' 를 빠뜨리면 두 구문이 하나로 붙는다.
        failureOf("CREATE FULLTEXT INDEX ft ON posts (content) ALTER TABLE users DROP COLUMN email");
        failureOf("CREATE DATABASE app ALTER TABLE users DROP COLUMN email");
    }

    @Test
    void validColumnDefinitionsAreNotMistakenForTypos() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("""
                ALTER TABLE users ADD COLUMN level INT UNSIGNED NOT NULL DEFAULT 0 COMMENT '등급' AFTER email;
                ALTER TABLE users ADD COLUMN at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6);
                ALTER TABLE users ADD COLUMN state ENUM('A', 'B') CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL DEFAULT 'A';
                ALTER TABLE users ADD COLUMN full_name VARCHAR(100) GENERATED ALWAYS AS (CONCAT(a, ' ', b)) STORED NOT NULL;
                ALTER TABLE users ADD COLUMN age INT CHECK (age > 0) NOT ENFORCED;
                ALTER TABLE users ADD COLUMN uid BINARY(16) NOT NULL;
                ALTER TABLE users ADD COLUMN seq BIGINT NOT NULL AUTO_INCREMENT UNIQUE KEY;
                ALTER TABLE users ADD COLUMN mood mood_type NOT NULL DEFAULT 'ok';
                ALTER TABLE users ADD COLUMN geom geometry(Point, 4326);
                ALTER TABLE users ADD COLUMN data JSONB NOT NULL DEFAULT '{}'::jsonb;
                alter table users add status varchar(20) default 'ACTIVE'::character varying not null;
                ALTER TABLE users ADD columns INT NOT NULL DEFAULT 1;
                ALTER TABLE users MODIFY nickname VARCHAR(50) CHARSET utf8mb4 NULL COMMENT '별명';
                ALTER TABLE users ALTER COLUMN age TYPE INTEGER USING age::integer;
                ALTER TABLE users ALTER COLUMN age SET DATA TYPE BIGINT;
                ALTER TABLE users ALTER COLUMN bio SET INVISIBLE;
                DROP TABLE IF EXISTS logs CASCADE;
                """);

        assertFalse(r.hasFailures(), () -> "unexpected failures: " + r.failures());
        assertEquals(17, r.totalStatements());
    }

    @Test
    void emptyOrCommentOnlyFileHasNoStatementsAndNoFailures() {
        SqlMigrationParser.ParseResult r = parser.parseSQL("-- nothing here\n\n");

        assertEquals(0, r.totalStatements());
        assertTrue(r.changes().isEmpty());
        assertFalse(r.hasFailures());
    }
}
