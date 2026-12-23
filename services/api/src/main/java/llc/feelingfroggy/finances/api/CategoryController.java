package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Objects;
import llc.feelingfroggy.finances.domain.Category;
import llc.feelingfroggy.finances.domain.CategoryKind;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.repo.CategoryRepository;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
@RequestMapping("/api/v1/categories")
public class CategoryController {

    private final CategoryRepository categories;
    private final CurrentUser currentUser;

    public CategoryController(CategoryRepository categories, CurrentUser currentUser) {
        this.categories = categories;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<CategoryView> list(@RequestParam(required = false) CategoryKind kind) {
        Long userId = currentUser.id();
        var found = kind == null
            ? categories.findByUserIdOrderByName(userId)
            : categories.findByUserIdAndKindOrderByName(userId, kind);
        return found.stream().map(CategoryView::of).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public CategoryView create(@Valid @RequestBody CreateCategory request) {
        Long userId = currentUser.id();
        var category = new Category(userId, request.name(), request.kind());

        if (request.parentId() != null) {
            var parent = categories.findByIdAndUserId(request.parentId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown parent"));
            category.moveUnder(parent, false);
        }

        return CategoryView.of(categories.save(category));
    }

    /**
     * Renames a category, puts it under another or takes it out, or retires it from the pickers.
     * Its history keeps it either way.
     *
     * <p>One request rather than one per change, so a rename and a move are both done or neither
     * is. A null leaves a field as it is, which is why taking a category out from under its parent
     * is a word of its own ({@code topLevel}) and not a null {@code parentId}.
     */
    @org.springframework.web.bind.annotation.PutMapping("/{id}")
    @Transactional
    public CategoryView update(@org.springframework.web.bind.annotation.PathVariable Long id,
                               @Valid @RequestBody UpdateCategory request) {
        Long userId = currentUser.id();
        var category = categories.findByIdAndUserId(id, userId)
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        boolean topLevel = Boolean.TRUE.equals(request.topLevel());
        if (topLevel && request.parentId() != null) {
            throw new DomainRuleViolation("Choose a category to put it under, or the top level, not both.");
        }
        // Read before anything changes: a query flushes pending changes first, and the flush would
        // meet the unique index before the sentence below could be said.
        var sameKind = categories.findByUserIdAndKindOrderByName(userId, category.getKind());
        if (topLevel) {
            category.moveUnder(null, false);
        } else if (request.parentId() != null) {
            var parent = categories.findByIdAndUserId(request.parentId(), userId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.BAD_REQUEST, "Unknown parent"));
            category.moveUnder(parent, sameKind.stream().anyMatch(c -> id.equals(parentOf(c))));
        }
        if (request.name() != null && !request.name().isBlank()) {
            category.setName(request.name().strip());
        }
        if (request.active() != null) {
            category.setActive(request.active());
        }
        if (sameKind.stream().anyMatch(c -> !c.getId().equals(id) && c.getName().equals(category.getName())
                && Objects.equals(parentOf(c), parentOf(category)))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "There is already a category called \""
                + category.getName() + "\" " + (category.getParent() == null ? "at the top level."
                    : "under \"" + category.getParent().getName() + "\"."));
        }
        return CategoryView.of(categories.saveAndFlush(category));
    }

    private static Long parentOf(Category category) {
        return category.getParent() == null ? null : category.getParent().getId();
    }

    /**
     * @param parentId the category to put it under; null leaves it where it is
     * @param topLevel true takes it out from under its parent
     */
    public record UpdateCategory(@Size(max = 160) String name, Boolean active, Long parentId, Boolean topLevel) {
    }

    public record CategoryView(Long id, String name, String kind, Long parentId, boolean active) {
        static CategoryView of(Category category) {
            return new CategoryView(category.getId(), category.getName(), category.getKind().code(),
                category.getParent() == null ? null : category.getParent().getId(),
                category.isActive());
        }
    }

    public record CreateCategory(
        @NotBlank @Size(max = 160) String name,
        @NotNull CategoryKind kind,
        Long parentId) {
    }
}
