package org.semanticweb.owlapi.dlesyntax;

import javax.annotation.Nullable;
import java.util.HashMap;
import java.util.Map;

/**
 * The RDFS and OWL predicates a triple is promoted through, rather than asserted with.
 *
 * <p>{@code (a, b) : rdfs:subPropertyOf} and {@code rdfs:subPropertyOf(a, b)} both used to
 * build {@code ObjectPropertyAssertion(rdfs:subPropertyOf a b)}: RDFS vocabulary declared as
 * one of the document's own object properties, both names typed {@code owl:NamedIndividual},
 * and nothing an OWL reasoner can act on. The RDF it serialised to was the right triple —
 * which is the point. A real {@code SubObjectPropertyOf} writes the <em>same</em> triple, so
 * recognising the predicate costs nothing in RDF and buys the axiom.
 *
 * <p>Only the predicates whose axiom fits on one line are here. Anything that needs a list
 * or a blank node — {@code owl:unionOf}, {@code owl:onProperty} and the rest of the
 * restriction vocabulary — is a triple in a graph, not a statement in a document, and is
 * left as an assertion.
 *
 * <p>Promotion is one-way on purpose. {@code (a, b) : rdfs:subClassOf} is written back as
 * {@code a ⊑ b}, so the first generation normalises and the second is stable.
 */
enum TriplePredicate {

    SUB_CLASS_OF(EntityTypeScanner.RDFS_NS + "subClassOf", Position.CLASS, Position.CLASS),
    SUB_PROPERTY_OF(EntityTypeScanner.RDFS_NS + "subPropertyOf",
        Position.PROPERTY, Position.PROPERTY),
    DOMAIN(EntityTypeScanner.RDFS_NS + "domain", Position.PROPERTY, Position.CLASS),
    /** The range of a data property is a datatype, so the object position stays open. */
    RANGE(EntityTypeScanner.RDFS_NS + "range", Position.PROPERTY, Position.OPEN),
    TYPE(EntityTypeScanner.RDF_NS + "type", Position.INDIVIDUAL, Position.CLASS),

    EQUIVALENT_CLASS(EntityTypeScanner.OWL_NS + "equivalentClass", Position.CLASS, Position.CLASS),
    EQUIVALENT_PROPERTY(EntityTypeScanner.OWL_NS + "equivalentProperty",
        Position.PROPERTY, Position.PROPERTY),
    INVERSE_OF(EntityTypeScanner.OWL_NS + "inverseOf",
        Position.OBJECT_PROPERTY, Position.OBJECT_PROPERTY),
    DISJOINT_WITH(EntityTypeScanner.OWL_NS + "disjointWith", Position.CLASS, Position.CLASS),
    SAME_AS(EntityTypeScanner.OWL_NS + "sameAs", Position.INDIVIDUAL, Position.INDIVIDUAL),
    DIFFERENT_FROM(EntityTypeScanner.OWL_NS + "differentFrom",
        Position.INDIVIDUAL, Position.INDIVIDUAL);

    /** What a position in the triple says about the name standing in it. */
    enum Position {
        CLASS,
        /** A property, of a kind the rest of the document decides. */
        PROPERTY,
        /** A property OWL only has in the object hierarchy. */
        OBJECT_PROPERTY,
        INDIVIDUAL,
        /** Says nothing: a data property's range is a datatype, an object property's a class. */
        OPEN
    }

    private final String iri;
    private final Position subject;
    private final Position object;

    TriplePredicate(String iri, Position subject, Position object) {
        this.iri = iri;
        this.subject = subject;
        this.object = object;
    }

    String iri() { return iri; }
    Position subjectPosition() { return subject; }
    Position objectPosition() { return object; }

    /** Whether the subject and object are tied: evidence on either reaches both. */
    boolean tiesBothEnds() {
        return subject == object && (subject == Position.PROPERTY || subject == Position.CLASS);
    }

    private static final Map<String, TriplePredicate> BY_IRI = new HashMap<>();
    static {
        for (TriplePredicate predicate : values()) BY_IRI.put(predicate.iri, predicate);
    }

    /** The predicate this IRI names, or null if a triple using it stays an assertion. */
    @Nullable
    static TriplePredicate forIri(@Nullable String iri) {
        return iri == null ? null : BY_IRI.get(iri);
    }
}
