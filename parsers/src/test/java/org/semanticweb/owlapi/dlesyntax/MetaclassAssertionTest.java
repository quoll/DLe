package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code T : rdfs:Datatype} declares T, rather than asserting it belongs to something.
 *
 * <p>DL has no way to say what kind of thing a name is, so DLe says it with whatever the
 * language does have. {@code T ⊑ rdfs:Literal} was one spelling; this is the other, and the
 * one a reader reaches for when the question is "what is this?" — it is also exactly what
 * {@code (T, rdfs:Datatype) : rdf:type} already meant, in the compact form.
 *
 * <p>Asserting membership would be a different claim: it would make {@code rdfs:Datatype} a
 * class of this document's own with T among its members.
 *
 * <p>Read in the pre-pass with the other datatype declarations, so a use of T above the
 * line resolves the same way as one below it. Without that, a range on T made its property
 * an object property and the document failed somewhere else entirely.
 */
class MetaclassAssertionTest {

    private static final String NS = "http://e.org/#";
    private static final String GL = "http://graphlake.net/types/";
    private static final String HEAD =
        "@prefix : <" + NS + ">\n@prefix graphlake: <" + GL + ">\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(HEAD + document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    @Test
    void aDatatypeIsDeclaredByTheAssertionForm() throws Exception {
        OWLOntology o = parse("graphlake:iso8601-date-interval : rdfs:Datatype\n");
        assertTrue(o.containsDatatypeInSignature(IRI.create(GL + "iso8601-date-interval")));
        assertFalse(o.axioms(AxiomType.CLASS_ASSERTION).findAny().isPresent(),
            "it says what the name is, not what it belongs to");
    }

    /**
     * The point of declaring it. A filler decides whether its property takes objects or
     * data, and a name nothing has declared is a class — so this used to make {@code live}
     * an object property and then fail on the sub-property axiom two lines down.
     */
    @Test
    void theDeclarationReachesAUseAboveIt() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "graphlake:iso8601-date-interval : rdfs:Datatype\n"
            + "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "⊤ ⊑ ∀live.graphlake:iso8601-date-interval\n"));
        assertTrue(o.containsDataPropertyInSignature(IRI.create(NS + "live")),
            "live ranges on a declared datatype, so it is a data property");
    }

    /** Order must not matter, which is why the pre-pass reads it. */
    @Test
    void theDeclarationMayComeAfterTheUse() throws Exception {
        OWLOntology o = assertDoesNotThrow(() -> parse(
            "Field ⊑ owl:topDataProperty\n"
            + "live ⊑ Field\n"
            + "⊤ ⊑ ∀live.graphlake:iso8601-date-interval\n"
            + "graphlake:iso8601-date-interval : rdfs:Datatype\n"));
        assertTrue(o.containsDataPropertyInSignature(IRI.create(NS + "live")));
    }

    @ParameterizedTest
    @CsvSource({
        "owl:Class,              X, CLASS",
        "owl:ObjectProperty,     Y, OBJECT_PROPERTY",
        "owl:DatatypeProperty,   Z, DATA_PROPERTY",
        "owl:AnnotationProperty, A, ANNOTATION_PROPERTY",
        "owl:NamedIndividual,    I, NAMED_INDIVIDUAL",
        "rdfs:Datatype,          T, DATATYPE",
    })
    void everyMetaclassDeclaresItsOwnKind(String metaclass, String name, String type)
            throws Exception {
        OWLOntology o = parse(name + " : " + metaclass + "\n");
        assertTrue(o.signature().anyMatch(e ->
                e.getIRI().equals(IRI.create(NS + name))
                && e.getEntityType().getName().equalsIgnoreCase(type.replace("_", ""))),
            () -> name + " : " + metaclass + " should declare a " + type + ", got "
                + o.signature().map(e -> e.getEntityType().getName())
                    .collect(java.util.stream.Collectors.toList()));
    }

    /** An ordinary class on the right is still an assertion about an individual. */
    @Test
    void anOrdinaryClassIsStillAnAssertion() throws Exception {
        OWLOntology o = parse("C ⊑ ⊤\na : C\n");
        assertTrue(o.axioms(AxiomType.CLASS_ASSERTION).findAny().isPresent());
    }

    /** And the compact form means what the triple already meant. */
    @Test
    void itAgreesWithTheRdfTypeTriple() throws Exception {
        assertEquals(
            parse("graphlake:x : rdfs:Datatype\n").getLogicalAxioms(),
            parse("(graphlake:x, rdfs:Datatype) : rdf:type\n").getLogicalAxioms());
        assertTrue(parse("graphlake:x : rdfs:Datatype\n")
            .containsDatatypeInSignature(IRI.create(GL + "x")));
    }

    // ── Pass one knows them too ─────────────────────────────────────────────

    /**
     * The visitor has known the metaclasses since this feature landed; the scanner had
     * not, so a document could say outright what a name was and pass one would still not
     * know. That matters wherever classification decides how a *different* line reads.
     */
    @Test
    void theScannerLearnsTheKindSoANeighbouringLineReadsRight() throws Exception {
        // `a ⊑ b` between two bare names is a class subsumption unless something makes
        // them properties. The assertion is the only thing here that does — and the names
        // are capitalised on purpose, because the reader's case heuristic reads a
        // lower-case pair as roles on its own and would carry the test without the
        // scanner knowing anything.
        OWLOntology o = parse("R : owl:ObjectProperty\nSub ⊑ R\n");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            () -> "Sub ⊑ R should be a sub-property axiom: " + o.getLogicalAxioms());
    }

    @Test
    void theDataSpellingReachesPassOneAsWell() throws Exception {
        // Capitalised for the same reason, and because the case heuristic yields an
        // OBJECT property and so could never produce this axiom by itself.
        OWLOntology o = parse("D : owl:DatatypeProperty\nSub ⊑ D\n");
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent(),
            () -> "Sub ⊑ D should be a sub-data-property axiom: " + o.getLogicalAxioms());
    }

    /** `X : owl:Class` says X is a class. It does not say owl:Class is one. */
    @Test
    void theMetaclassItselfIsNotAClassOfThisDocument() throws Exception {
        OWLOntology o = parse("X : owl:Class\n");
        assertFalse(o.containsClassInSignature(
                IRI.create("http://www.w3.org/2002/07/owl#Class")),
            "owl:Class is the vocabulary of the statement, not a class of this document");
        assertTrue(o.containsClassInSignature(IRI.create(NS + "X")));
    }

    /** And the subject of one is not an individual, as an assertion's subject would be. */
    @Test
    void theSubjectIsNotAnIndividual() throws Exception {
        OWLOntology o = parse("X : owl:Class\n");
        assertFalse(o.axioms(AxiomType.CLASS_ASSERTION).findAny().isPresent());
        assertFalse(o.containsIndividualInSignature(IRI.create(NS + "X")));
    }
}
