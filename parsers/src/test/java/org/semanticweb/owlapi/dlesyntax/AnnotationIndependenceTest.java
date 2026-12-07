package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.*;

import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * An annotation does not change which axioms a document asserts.
 *
 * <p>OWL 2 gives annotations no part in the semantics — the direct semantics ignores them,
 * and an annotation's subject is an IRI rather than an entity — so adding a label cannot
 * change what a document says. It did. Where a property hierarchy was judged to end
 * depended on which of its members happened to carry an annotation, so one {@code @label}
 * turned two class subsumptions into two sub-property axioms.
 *
 * <p>That came from a pass which pushed a dual declaration down through sub-properties
 * carrying no annotation assertions and stopped at ones that did. Its own documentation
 * said as much, and the comment on the exemption added later said what it cost: the
 * mechanism "made the whole mechanism work on labelled documents such as SNOMED CT
 * extracts and fail silently on unlabelled ones". The corpus never showed it, because
 * SNOMED CT and Foundation label everything.
 *
 * <p>The scan settles the question on its own, from the subsumption graph, so the pass is
 * gone and these documents agree.
 */
class AnnotationIndependenceTest {

    private static final String NS = "http://example.org/a#";

    /** A property hierarchy several levels deep, beside a class branch under one root. */
    private static final String DOCUMENT =
        "@prefix : <" + NS + ">\n"
        + "root ⊑ ⊤\n"
        + "C ⊑ root\n"
        + "linkage ⊑ root\n"
        + "attr ⊑ linkage\n"
        + "r ⊑ attr\n"
        + "∃r.⊤ ⊑ C\n";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    /** Every logical axiom, so an annotation's own assertion is not part of the comparison. */
    private Set<String> logicalAxioms(OWLOntology ontology) {
        return ontology.logicalAxioms().map(Object::toString).collect(Collectors.toSet());
    }

    @Test
    void addingALabelChangesNothing() throws Exception {
        assertEquals(logicalAxioms(parse(DOCUMENT)),
                     logicalAxioms(parse(DOCUMENT + "@label attr \"x\"\n")),
                     "a label carries no semantics, so it cannot change an axiom");
    }

    @Test
    void labellingEveryNameChangesNothingEither() throws Exception {
        assertEquals(logicalAxioms(parse(DOCUMENT)),
                     logicalAxioms(parse(DOCUMENT
                         + "@label attr \"x\"\n@label linkage \"y\"\n@label r \"z\"\n")),
                     "nor does labelling all of them");
    }

    /**
     * And the answer is the one the labelled reading used to give: a name below a property
     * is a property. The unlabelled document used to record these as class subsumptions,
     * so a reasoner was told nothing about them as properties.
     */
    @Test
    void theHierarchyIsReadAsProperties() throws Exception {
        OWLOntology o = parse(DOCUMENT);
        assertTrue(o.containsAxiom(sub("r", "attr")), () -> o.getLogicalAxioms().toString());
        assertTrue(o.containsAxiom(sub("attr", "linkage")),
            () -> o.getLogicalAxioms().toString());
    }

    private OWLAxiom sub(String child, String parent) {
        OWLDataFactory df = OWLManager.getOWLDataFactory();
        return df.getOWLSubObjectPropertyOfAxiom(
            df.getOWLObjectProperty(IRI.create(NS + child)),
            df.getOWLObjectProperty(IRI.create(NS + parent)));
    }
}
