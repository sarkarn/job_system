package io.github.sarkarn.kheya.definition;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SqlDefinitionTest {

    @Test
    void namedParameters_becomeBindMarkers_butNotInsideQuotesCommentsOrCasts() {
        SqlDefinition.Parsed parsed = SqlDefinition.parse(
                "UPDATE t SET note = 'at :noon', \"col:x\" = $$ :inside $$, day = :asOf::date"
                        + " /* :comment */ WHERE id = :id AND tag = $tag$ it's :fine $tag$ AND d2 = :asOf -- :tail");

        assertThat(parsed.jdbc()).isEqualTo(
                "UPDATE t SET note = 'at :noon', \"col:x\" = $$ :inside $$, day = ?::date"
                        + " /* :comment */ WHERE id = ? AND tag = $tag$ it's :fine $tag$ AND d2 = ? -- :tail");
        assertThat(parsed.names()).containsExactly("asOf", "id", "asOf");
        assertThat(parsed.distinctNames()).containsExactly("asOf", "id");
        assertThat(SqlDefinition.parse("SELECT 'it''s :not' || :yes").names()).containsExactly("yes");
        assertThat(SqlDefinition.parse("SELECT E'it\\'s :not' || :yes, name FROM t").jdbc())
                .isEqualTo("SELECT E'it\\'s :not' || ?, name FROM t");
        assertThat(SqlDefinition.parse("SELECT note FROM t WHERE code = 'E' AND x = :x").names()).containsExactly("x");
    }

    @Test
    void unsafeOrBrokenStatements_areRefused() {
        assertThatThrownBy(() -> new SqlDefinition("w", "DELETE FROM {{param.table}}", null))
                .hasMessageContaining("{{...}} is not allowed in SQL");
        assertThatThrownBy(() -> new SqlDefinition("w", "SELECT * FROM t WHERE id = ?", null))
                .hasMessageContaining("use :name");
        assertThatThrownBy(() -> new SqlDefinition("w", "SELECT 'open", null)).hasMessageContaining("unclosed");
        assertThatThrownBy(() -> new SqlDefinition("w", "SELECT 1", 0)).hasMessageContaining("timeoutSeconds");
        assertThat(new SqlDefinition("w", "SELECT 1", null).timeoutSeconds()).isEqualTo(300);
    }
}
