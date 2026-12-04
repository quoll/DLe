package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.formats.DLESyntaxDocumentFormat;
import org.semanticweb.owlapi.io.StreamDocumentTarget;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.*;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A triple whose predicate OWL or RDFS already defines builds the axiom, not an assertion.
 *
 * <p>Both spellings parse — {@code (a, b) : p} and {@code p(a, b)} — and both used to build
 * {@code ObjectPropertyAssertion(rdfs:subPropertyOf a b)}: RDFS vocabulary declared as one
 * of the document's own object properties, both names additionally typed
 * {@code owl:NamedIndividual}, and nothing a reasoner can act on.
 *
 * <p>The RDF was never wrong — {@code <a> rdfs:subPropertyOf <b>} is the triple either way,
 * and a real {@code SubObjectPropertyOf} serialises to exactly that. Recognising the
 * predicate costs nothing in RDF and buys the axiom.
 */
class TriplePromotionTest {

    private static final String NS = "http://example.org/t#";
    private static final String HEAD = "@prefix : <" + NS + ">\n";

    private IRI iri(String local) {
        return IRI.create(NS + local);
    }

    private OWLOntology parse(String document) throws Exception {
        return parseFull(HEAD + document);
    }

    private OWLOntology parseFull(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    private String write(OWLOntology ontology) throws Exception {
        DLESyntaxDocumentFormat format = new DLESyntaxDocumentFormat();
        format.setDefaultPrefix(NS);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ontology.getOWLOntologyManager().saveOntology(ontology, format,
            new StreamDocumentTarget(out));
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    private boolean has(OWLOntology o, AxiomType<?> type) {
        return o.axioms(type).findAny().isPresent();
    }

    // ── every predicate in the table ────────────────────────────────────────

    @ParameterizedTest
    @CsvSource({
        "rdfs:subClassOf,        SubClassOf",
        "rdfs:subPropertyOf,     SubObjectPropertyOf",
        "rdfs:domain,            ObjectPropertyDomain",
        "rdfs:range,             ObjectPropertyRange",
        "rdf:type,               ClassAssertion",
        "owl:equivalentClass,    EquivalentClasses",
        "owl:equivalentProperty, EquivalentObjectProperties",
        "owl:inverseOf,          InverseObjectProperties",
        "owl:disjointWith,       DisjointClasses",
        "owl:sameAs,             SameIndividual",
        "owl:differentFrom,      DifferentIndividuals",
    })
    void eachRecognisedPredicateBuildsItsAxiom(String predicate, String axiomType)
            throws Exception {
        OWLOntology o = parse("(a, b) : " + predicate + "\n");
        assertTrue(o.axioms().anyMatch(a -> a.getAxiomType().toString().equals(axiomType)),
            () -> predicate + " should build " + axiomType + ", got: " + types(o));
        assertFalse(has(o, AxiomType.OBJECT_PROPERTY_ASSERTION),
            () -> predicate + " should not stay an assertion: " + types(o));
    }

    /** The two spellings mean the same thing and must not come apart. */
    @ParameterizedTest
    @ValueSource(strings = {
        "rdfs:subClassOf", "rdfs:subPropertyOf", "rdfs:domain", "rdfs:range", "rdf:type",
        "owl:equivalentClass", "owl:equivalentProperty", "owl:inverseOf",
        "owl:disjointWith", "owl:sameAs", "owl:differentFrom",
    })
    void bothSpellingsAgree(String predicate) throws Exception {
        assertEquals(types(parse("(a, b) : " + predicate + "\n")),
                     types(parse(predicate + "(a, b)\n")),
                     () -> "the colon form and the FOL form differ for " + predicate);
    }

    private String types(OWLOntology o) {
        return o.axioms().map(a -> a.getAxiomType().toString()).sorted()
            .reduce("", (x, y) -> x + " " + y);
    }

    // ── what the promotion stops doing ──────────────────────────────────────

    @Test
    void theVocabularyIsNoLongerOneOfTheDocumentsProperties() throws Exception {
        OWLOntology o = parse("(a, b) : rdfs:subPropertyOf\n");
        assertFalse(o.objectPropertiesInSignature().anyMatch(p ->
            p.getIRI().toString().startsWith("http://www.w3.org/2000/01/rdf-schema#")),
            "rdfs:subPropertyOf was declared as a user object property");
    }

    @Test
    void theNamesAreNoLongerIndividualsAsWell() throws Exception {
        OWLOntology o = parse("(a, b) : rdfs:subClassOf\n");
        assertFalse(o.individualsInSignature().findAny().isPresent(),
            "a subsumption is not about individuals; both names were typed as ones");
    }

    @Test
    void anUnrecognisedPredicateIsStillAnAssertion() throws Exception {
        OWLOntology o = parse("(a, b) : knows\n");
        assertTrue(has(o, AxiomType.OBJECT_PROPERTY_ASSERTION),
            "only the vocabulary OWL defines is promoted");
    }

    /** Vocabulary that needs a list or a blank node is a graph, not a statement. */
    @Test
    void vocabularyThatCannotFitOneLineIsLeftAlone() throws Exception {
        assertTrue(has(parse("(a, b) : owl:unionOf\n"), AxiomType.OBJECT_PROPERTY_ASSERTION));
        assertTrue(has(parse("(a, b) : owl:onProperty\n"), AxiomType.OBJECT_PROPERTY_ASSERTION));
    }

    // ── the kind-dependent three ────────────────────────────────────────────

    @Test
    void domainFollowsThePropertysKind() throws Exception {
        assertTrue(has(parse("p ⊑ owl:topDataProperty\nC ⊑ ⊤\n(p, C) : rdfs:domain\n"),
            AxiomType.DATA_PROPERTY_DOMAIN));
        assertTrue(has(parse("p ⊑ owl:topObjectProperty\nC ⊑ ⊤\n(p, C) : rdfs:domain\n"),
            AxiomType.OBJECT_PROPERTY_DOMAIN));
        assertTrue(has(parse("ap range C\n(ap, C) : rdfs:domain\n"),
            AxiomType.ANNOTATION_PROPERTY_DOMAIN));
    }

    @Test
    void rangeFollowsThePropertysKind() throws Exception {
        assertTrue(has(parse("p ⊑ owl:topDataProperty\n(p, xsd:string) : rdfs:range\n"),
            AxiomType.DATA_PROPERTY_RANGE));
        assertTrue(has(parse("p ⊑ owl:topObjectProperty\nC ⊑ ⊤\n(p, C) : rdfs:range\n"),
            AxiomType.OBJECT_PROPERTY_RANGE));
    }

    @Test
    void subPropertyOfFollowsThePropertysKind() throws Exception {
        assertTrue(has(parse("q ⊑ owl:topDataProperty\np ⊑ owl:topDataProperty\n"
            + "(p, q) : rdfs:subPropertyOf\n"), AxiomType.SUB_DATA_PROPERTY));
        assertTrue(has(parse("ap range C\nbp range C\n(ap, bp) : rdfs:subPropertyOf\n"),
            AxiomType.SUB_ANNOTATION_PROPERTY_OF));
    }

    /**
     * The triple is evidence, not only a statement: both ends are tied, so a kind known at
     * one reaches the other.
     *
     * <p>Without that, {@code (p, q) : rdfs:subPropertyOf} with {@code q} a data property
     * built {@code SubObjectPropertyOf(p q)} — an object property beneath a data property,
     * which OWL does not have — and said nothing about it.
     */
    @Test
    void aTripleCarriesTheKindAcrossBothEnds() throws Exception {
        OWLOntology o = parse("q ⊑ owl:topDataProperty\n(p, q) : rdfs:subPropertyOf\n");
        assertTrue(has(o, AxiomType.SUB_DATA_PROPERTY),
            () -> "the kind should reach p from q: " + types(o));
        assertTrue(o.dataPropertiesInSignature().anyMatch(x -> x.getIRI().equals(iri("p"))));
        assertFalse(o.objectPropertiesInSignature().anyMatch(x -> x.getIRI().equals(iri("p"))),
            "p cannot be both");
    }

    /** A domain triple is enough on its own to make its subject a property. */
    @Test
    void aTripleTellsTheScanWhatItsSubjectIs() throws Exception {
        OWLOntology o = parse("C ⊑ ⊤\nq ⊑ owl:topObjectProperty\n"
            + "(p, C) : rdfs:domain\np ⊑ q\n");
        assertTrue(has(o, AxiomType.SUB_OBJECT_PROPERTY),
            () -> "p ⊑ q is a sub-property axiom because the triple said p is one: "
                + types(o));
    }

    // ── rdf:type has two meanings ───────────────────────────────────────────

    @Test
    void typeAgainstAMetaclassDeclaresRatherThanAsserts() throws Exception {
        OWLOntology o = parse("(X, owl:Class) : rdf:type\n(Y, owl:ObjectProperty) : rdf:type\n");
        assertTrue(o.classesInSignature().anyMatch(c -> c.getIRI().equals(iri("X"))));
        assertTrue(o.objectPropertiesInSignature().anyMatch(p -> p.getIRI().equals(iri("Y"))));
        assertFalse(has(o, AxiomType.CLASS_ASSERTION),
            "`X rdf:type owl:Class` says what X is, not that it belongs to owl:Class");
    }

    @Test
    void typeAgainstAnOrdinaryClassIsStillAClassAssertion() throws Exception {
        OWLOntology o = parse("C ⊑ ⊤\n(a, C) : rdf:type\n");
        assertTrue(has(o, AxiomType.CLASS_ASSERTION));
    }

    // ── writing ─────────────────────────────────────────────────────────────

    /**
     * Promotion is one-way on purpose: the first generation normalises the triple into the
     * DL spelling and the second is stable. The document is not returned verbatim, which
     * is the point — it now says the same thing in the form the language has for it.
     */
    @Test
    void aTripleIsWrittenBackInTheSpellingDLeHasForIt() throws Exception {
        String once = write(parse("C ⊑ ⊤\nD ⊑ ⊤\n(C, D) : rdfs:subClassOf\n(a, C) : rdf:type\n"));
        assertTrue(once.contains("C ⊑ D"), () -> once);
        assertTrue(once.contains("a : C"), () -> once);
        assertFalse(once.contains("rdfs:subClassOf"), () -> once);
        assertEquals(once, write(parseFull(once)), "and the second generation is stable");
    }
}
