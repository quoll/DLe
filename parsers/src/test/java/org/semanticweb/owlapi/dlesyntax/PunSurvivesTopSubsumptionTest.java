package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code X ⊑ ⊤} says X is a class. It does not say X is only a class.
 *
 * <p>It records CLASS at STATED, the firmest certainty there is, and a role proved by a
 * *position* — a range, an inverse, a chain — records POSITIONAL. Comparing the two,
 * {@code retractRoleGuessesBeatenByClassEvidence} withdrew the role, so a name the
 * document had proved to be a property on one line and a class on another stopped being
 * punned. The super then resolved to a class, and {@code p ⊑ q} beneath it coerced
 * {@code p} to a class as well — inventing a class identity for a name only ever used as
 * a property (#75).
 *
 * <p>The method's own description already said what it should do: withdraw a *guess* the
 * document contradicted. A guess is DEFAULTED or GUESSED; from PROPAGATED up is evidence.
 */
class PunSurvivesTopSubsumptionTest {

    private static final String NS = "http://example.org/p#";

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(
            new StringDocumentSource("@prefix : <" + NS + ">\nC ⊑ ⊤\n" + document),
            result, result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    /** A range proves q is a property; `q ⊑ ⊤` proves it is a class. Both are true. */
    private static final String Q_PROVED_PUN = "∃q.⊤ ⊑ C\n⊤ ⊑ ∀q.C\nq ⊑ ⊤\n";
    /** `∃q.⊤` alone says "a role" without saying which — DEFAULTED, a guess. */
    private static final String Q_GUESSED = "∃q.⊤ ⊑ C\nq ⊑ ⊤\n";
    /** A domain and a range of its own: p is a property, and nothing says it is a class. */
    private static final String P_IS_A_PROPERTY = "∃p.⊤ ⊑ C\n⊤ ⊑ ∀p.C\n";

    @Test
    void aProvedPunKeepsItsRoleAndItsSubPropertyKeepsItsKind() throws Exception {
        OWLOntology o = parse(Q_PROVED_PUN + P_IS_A_PROPERTY + "p ⊑ q\n");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            () -> "p ⊑ q is a sub-property axiom: " + o.getLogicalAxioms());
        assertFalse(o.containsClassInSignature(IRI.create(NS + "p")),
            "and p is not given a class identity it never had");
    }

    /** The name itself stays both, which is what a pun is. */
    @Test
    void theNameIsStillBoth() throws Exception {
        OWLOntology o = parse(Q_PROVED_PUN);
        assertTrue(o.containsObjectPropertyInSignature(IRI.create(NS + "q")));
        assertTrue(o.containsClassInSignature(IRI.create(NS + "q")));
    }

    /**
     * A guess is still withdrawn, which is the whole purpose of the method. `∃q.⊤` says
     * "a role" without saying which kind, so it is DEFAULTED — and `q ⊑ ⊤` contradicts it.
     */
    @Test
    void aMerelyGuessedRoleIsStillWithdrawn() throws Exception {
        OWLOntology o = parse(Q_GUESSED + "p ⊑ q\n");
        assertTrue(o.axioms(AxiomType.SUBCLASS_OF).anyMatch(a ->
                !a.getSubClass().isAnonymous()
                && a.getSubClass().asOWLClass().getIRI().equals(IRI.create(NS + "p"))),
            () -> "nothing proved q a property, so this is a class subsumption: "
                + o.getLogicalAxioms());
        assertFalse(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            () -> "and not a sub-property axiom: " + o.getLogicalAxioms());
        // Not asserted: that q is absent from the object-property signature. `∃q.⊤ ⊑ C`
        // builds an ObjectPropertyDomain axiom, which puts it there whatever the role set
        // says — the retraction governs how `p ⊑ q` reads, not what the domain axiom is.
    }

    /**
     * The shape SNOMED CT has — a punned root with unclassified names beneath it — is
     * untouched: the children are roles, because being the parent of roles is what makes
     * the name punned in the first place.
     */
    @Test
    void aChildWithNoEvidenceOfItsOwnIsStillARole() throws Exception {
        OWLOntology o = parse("q ⊑ owl:topObjectProperty\nq ⊑ ⊤\np ⊑ q\n");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent(),
            () -> o.getLogicalAxioms().toString());
    }

    /** And the operator still asks for the role reading outright. */
    @Test
    void theRoleInclusionOperatorIsUnaffected() throws Exception {
        OWLOntology o = parse(Q_PROVED_PUN + "p ⊑ᵣ q\n");
        assertTrue(o.axioms(AxiomType.SUB_OBJECT_PROPERTY).findAny().isPresent());
    }

    /** A data property proved by its range behaves the same way. */
    @Test
    void aDataPropertyPunKeepsItsKindToo() throws Exception {
        OWLOntology o = parse("⊤ ⊑ ∀q.xsd:string\nq ⊑ ⊤\n⊤ ⊑ ∀p.xsd:string\np ⊑ q\n");
        assertTrue(o.axioms(AxiomType.SUB_DATA_PROPERTY).findAny().isPresent(),
            () -> o.getLogicalAxioms().toString());
    }
}
