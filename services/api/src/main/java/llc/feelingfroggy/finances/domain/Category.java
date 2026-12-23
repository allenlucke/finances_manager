package llc.feelingfroggy.finances.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;

/**
 * One table replacing the legacy {@code expenseCategory} + {@code incomeCategory}, which were the
 * same table twice with a different word in the name.
 *
 * <p>{@code parent} allows grouping ("Utilities" → "Electric"). Names are unique per parent rather
 * than globally, so "Utilities → Electric" and "Home → Electric" can coexist.
 */
@Entity
@Table(name = "category")
public class Category extends UserOwned {

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "parent_id")
    private Category parent;

    @Column(name = "name", nullable = false, length = 160)
    private String name;

    @Convert(converter = CategoryKind.Conv.class)
    @Column(name = "kind", nullable = false, length = 20)
    private CategoryKind kind;

    @Column(name = "is_active", nullable = false)
    private boolean active = true;

    protected Category() {
    }

    public Category(Long userId, String name, CategoryKind kind) {
        super(userId);
        this.name = name;
        this.kind = kind;
    }

    public Category getParent() {
        return parent;
    }

    /**
     * Puts this category under another, or at the top level when {@code parent} is null.
     *
     * <p>One level deep. A giving plan counts a category and its children, not its grandchildren,
     * so a deeper tree would show money on a screen that a total then left out. Same kind only: an
     * expense nested under an income category would make every roll-up meaningless.
     *
     * @param hasChildren whether other categories sit under this one
     */
    public void moveUnder(Category parent, boolean hasChildren) {
        if (parent != null) {
            // Getters, not fields: another category's parent arrives as a lazy proxy, whose fields are null.
            if (getId() != null && getId().equals(parent.getId())) {
                throw new DomainRuleViolation("A category cannot go under itself.");
            }
            if (parent.getKind() != kind) {
                throw new DomainRuleViolation("\"" + name + "\" is " + article(kind) + " category and \"" + parent.getName()
                    + "\" is " + article(parent.getKind()) + " category. A category goes under one of its own kind.");
            }
            if (hasChildren) {
                throw new DomainRuleViolation("\"" + name + "\" has categories under it, so it cannot go under "
                    + "another. Categories nest one level deep.");
            }
            if (parent.getParent() != null) {
                throw new DomainRuleViolation("\"" + parent.getName() + "\" is itself under another category, so nothing "
                    + "can go under it. Categories nest one level deep.");
            }
        }
        this.parent = parent;
    }

    private static String article(CategoryKind kind) {
        return "an " + kind.code();
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public CategoryKind getKind() {
        return kind;
    }

    public void setKind(CategoryKind kind) {
        this.kind = kind;
    }

    public boolean isActive() {
        return active;
    }

    public void setActive(boolean active) {
        this.active = active;
    }
}
