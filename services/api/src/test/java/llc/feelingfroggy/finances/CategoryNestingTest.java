package llc.feelingfroggy.finances;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import llc.feelingfroggy.finances.support.ApiClient;
import llc.feelingfroggy.finances.support.PostgresIntegrationTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;


/** Renaming a category and putting it under another: what is allowed, and the sentence when it is not. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@DisplayName("Renaming and nesting categories")
class CategoryNestingTest extends PostgresIntegrationTest {

    @Autowired private JdbcTemplate jdbc;
    @LocalServerPort private int port;

    private ApiClient api;

    @BeforeEach
    void setUp() {
        cleanDatabase(jdbc);
        api = new ApiClient(port);
        api.primeCsrf();
        api.postJson("/api/v1/setup", Map.of("email", "owner@finances.invalid",
            "displayName", "Owner", "password", "a-long-enough-passphrase"));
        api.login("owner@finances.invalid", "a-long-enough-passphrase");
    }

    private long category(String name, String kind) {
        return api.postJson("/api/v1/categories", Map.of("name", name, "kind", kind)).json().get("id").asLong();
    }

    private ApiClient.Response change(long id, Map<String, Object> change) {
        return api.putJson("/api/v1/categories/" + id, change);
    }

    private void refused(ApiClient.Response response, int status, String sentence) {
        assertThat(response.status()).as(response.body()).isEqualTo(status);
        assertThat(response.json().get("detail").asText()).isEqualTo(sentence);
    }

    private Long parentOf(long id) {
        return jdbc.queryForObject("SELECT parent_id FROM category WHERE id = ?", Long.class, id);
    }

    @Test
    @DisplayName("a category is renamed, put under another, left there by a rename, and taken out")
    void renameAndMove() {
        long utilities = category("Utilities", "expense");
        long power = category("Power", "expense");

        // Both in one request.
        var moved = change(power, Map.of("name", "Electric", "parentId", utilities));
        assertThat(moved.status()).as(moved.body()).isEqualTo(200);
        assertThat(moved.json().get("name").asText()).isEqualTo("Electric");
        assertThat(moved.json().get("parentId").asLong()).isEqualTo(utilities);

        // A field left out stays: renaming does not take it out.
        assertThat(change(power, Map.of("name", "Electricity")).json().get("parentId").asLong()).isEqualTo(utilities);

        var out = change(power, Map.of("topLevel", true));
        assertThat(out.status()).isEqualTo(200);
        assertThat(out.json().get("parentId").isNull()).isTrue();
        assertThat(out.json().get("name").asText()).isEqualTo("Electricity");
    }

    @Test
    @DisplayName("the same kind, one level deep, and never itself")
    void rules() {
        long utilities = category("Utilities", "expense");
        long electric = category("Electric", "expense");
        long home = category("Home", "expense");
        long pay = category("Pay", "income");
        assertThat(change(electric, Map.of("parentId", utilities)).status()).isEqualTo(200);

        refused(change(home, Map.of("parentId", home)), 422, "A category cannot go under itself.");
        refused(change(home, Map.of("parentId", pay)), 422, "\"Home\" is an expense category and \"Pay\" is an "
            + "income category. A category goes under one of its own kind.");
        refused(change(utilities, Map.of("parentId", home)), 422, "\"Utilities\" has categories under it, so it "
            + "cannot go under another. Categories nest one level deep.");
        refused(change(home, Map.of("parentId", electric)), 422, "\"Electric\" is itself under another category, "
            + "so nothing can go under it. Categories nest one level deep.");
        refused(change(home, Map.of("parentId", utilities, "topLevel", true)), 422,
            "Choose a category to put it under, or the top level, not both.");
        refused(change(home, Map.of("parentId", 999_999)), 400, "Unknown parent");
        assertThat(change(999_999, Map.of("name", "Nothing")).status()).isEqualTo(404);
        assertThat(parentOf(home)).isNull();
        assertThat(parentOf(utilities)).isNull();

        // A new category is held to the same rules.
        refused(api.postJson("/api/v1/categories", Map.of("name", "Night rate", "kind", "expense", "parentId", electric)),
            422, "\"Electric\" is itself under another category, so nothing can go under it. "
                + "Categories nest one level deep.");
        refused(api.postJson("/api/v1/categories", Map.of("name", "Bonus", "kind", "expense", "parentId", pay)),
            422, "\"Bonus\" is an expense category and \"Pay\" is an income category. "
                + "A category goes under one of its own kind.");
    }

    @Test
    @DisplayName("a name is unique beside its neighbours, and the refusal says where the other one is")
    void names() {
        long utilities = category("Utilities", "expense");
        long electric = category("Electric", "expense");
        assertThat(change(electric, Map.of("parentId", utilities)).status()).isEqualTo(200);
        // The same name in a different place is a different category.
        long other = category("Electric", "expense");

        refused(change(other, Map.of("parentId", utilities)), 409,
            "There is already a category called \"Electric\" under \"Utilities\".");
        refused(change(other, Map.of("name", "Utilities")), 409,
            "There is already a category called \"Utilities\" at the top level.");
        refused(change(electric, Map.of("topLevel", true)), 409,
            "There is already a category called \"Electric\" at the top level.");
        assertThat(parentOf(other)).isNull();
        assertThat(parentOf(electric)).isEqualTo(utilities);
    }
}
