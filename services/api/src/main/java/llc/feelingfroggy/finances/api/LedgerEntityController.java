package llc.feelingfroggy.finances.api;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import llc.feelingfroggy.finances.domain.DomainRuleViolation;
import llc.feelingfroggy.finances.domain.EntityKind;
import llc.feelingfroggy.finances.domain.LedgerEntity;
import llc.feelingfroggy.finances.repo.LedgerEntityRepository;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/** Personal, Feeling Froggy LLC, or held for someone else. Everything else hangs off one of these. */
@RestController
@RequestMapping("/api/v1/entities")
public class LedgerEntityController {

    private final LedgerEntityRepository entities;
    private final CurrentUser currentUser;

    public LedgerEntityController(LedgerEntityRepository entities, CurrentUser currentUser) {
        this.entities = entities;
        this.currentUser = currentUser;
    }

    @GetMapping
    public List<EntityView> list() {
        return entities.findByUserIdOrderByName(currentUser.id())
            .stream().map(EntityView::of).toList();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    public EntityView create(@Valid @RequestBody CreateEntity request) {
        String name = request.name().strip();
        refuseTaken(name, null);
        return EntityView.of(entities.save(new LedgerEntity(currentUser.id(), name, request.kind())));
    }

    /**
     * Renames a set of books. Its accounts and history follow, because they point at it by id.
     *
     * <p>The name only. What kind of books they are decides which totals their accounts count in,
     * so changing it would restate history; an account moves to books of another kind instead.
     */
    @PutMapping("/{id}")
    @Transactional
    public EntityView rename(@PathVariable Long id, @RequestBody RenameEntity request) {
        var entity = entities.findByIdAndUserId(id, currentUser.id())
            .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "No set of books with that id."));
        String name = request.name() == null ? "" : request.name().strip();
        if (name.isEmpty()) {
            throw new DomainRuleViolation("A set of books needs a name.");
        }
        if (name.length() > 120) {
            throw new DomainRuleViolation("A name for a set of books is at most 120 characters.");
        }
        refuseTaken(name, id);
        entity.setName(name);
        return EntityView.of(entities.saveAndFlush(entity));
    }

    /** Said here because the unique constraint would refuse it without saying which name. */
    private void refuseTaken(String name, Long self) {
        if (entities.findByUserIdOrderByName(currentUser.id()).stream()
                .anyMatch(other -> other.getName().equals(name) && !other.getId().equals(self))) {
            throw new ResponseStatusException(HttpStatus.CONFLICT,
                "There is already a set of books called \"" + name + "\".");
        }
    }

    public record EntityView(Long id, String name, String kind, boolean active) {
        static EntityView of(LedgerEntity entity) {
            return new EntityView(entity.getId(), entity.getName(), entity.getKind().code(),
                entity.isActive());
        }
    }

    public record RenameEntity(String name) {
    }

    public record CreateEntity(@NotBlank @Size(max = 120) String name, @NotNull EntityKind kind) {
    }
}
