package org.semanticweb.owlapi.dlesyntax;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.semanticweb.owlapi.apibinding.OWLManager;
import org.semanticweb.owlapi.io.StringDocumentSource;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLOntology;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A relative {@code @version} is resolved against the ontology IRI.
 *
 * <p>A version IRI is usually the ontology's own IRI with a version on the end, so writing
 * it in full repeats the document's identity on the line below where it was just declared.
 * {@code @version <3.0>} says the same thing more briefly (#47).
 *
 * <p>Deliberately not RFC 3986 resolution: resolving {@code 3.0} against
 * {@code http://example.com/my} the ordinary way replaces the last path segment and gives
 * {@code http://example.com/3.0}, a sibling rather than a version. The reference is
 * appended instead, with a {@code #} inserted when the ontology IRI ends in neither
 * separator.
 */
class RelativeVersionIriTest {

    private OWLOntology parse(String document) throws Exception {
        OWLOntology result = OWLManager.createOWLOntologyManager().createOntology();
        new DLEOntologyParser().parse(new StringDocumentSource(document), result,
            result.getOWLOntologyManager().getOntologyLoaderConfiguration());
        return result;
    }

    private String versionOf(OWLOntology o) {
        return o.getOntologyID().getVersionIRI().map(IRI::toString).orElse(null);
    }

    @CsvSource({
        // ontology IRI,                    version written,  what it resolves to
        "http://www.example.com/my/,        <3.0>,            http://www.example.com/my/3.0",
        "http://www.example.com/my/,        '\"3.0\"',        http://www.example.com/my/3.0",
        "http://www.example.com/my#,        <3.0>,            http://www.example.com/my#3.0",
        // No separator: a `#` is inserted, which is the whole of the special rule.
        "http://www.example.com/my,         <3.0>,            http://www.example.com/my#3.0",
        // A reference carrying its own separator keeps it, and the base keeps its path.
        "http://www.example.com/my/,        <#3.0>,           http://www.example.com/my/#3.0",
        "http://www.example.com/my/,        </3.0>,           http://www.example.com/my/3.0",
        "http://www.example.com/my#,        <#3.0>,           http://www.example.com/my#3.0",
        // A version that is not a bare number is nothing special.
        "http://www.example.com/my/,        <v2/beta>,        http://www.example.com/my/v2/beta",
    })
    @ParameterizedTest
    void aRelativeVersionIsAppendedToTheOntologyIri(String ontology, String version,
                                                    String expected) throws Exception {
        OWLOntology o = parse(
            "@ontology <" + ontology + ">\n@version " + version + "\n\nA ⊑ B\n");
        assertEquals(expected, versionOf(o));
    }

    /** The prelude admits either order, so resolution cannot happen as the line is read. */
    @Test
    void theVersionMayBeDeclaredBeforeTheOntology() throws Exception {
        OWLOntology o = parse(
            "@version <3.0>\n@ontology <http://www.example.com/my/>\n\nA ⊑ B\n");
        assertEquals("http://www.example.com/my/3.0", versionOf(o));
    }

    /** An absolute version is read exactly as given — this is sugar, not a rewrite. */
    @Test
    void anAbsoluteVersionIsUntouched() throws Exception {
        OWLOntology o = parse("@ontology <http://www.example.com/my/>\n"
            + "@version <http://elsewhere.example/v/9>\n\nA ⊑ B\n");
        assertEquals("http://elsewhere.example/v/9", versionOf(o));
    }

    /**
     * With nothing to resolve against, the pair is refused by the check that already
     * existed — and its message is the one that explains the problem, so it must not be
     * displaced by a resolution failure.
     */
    @Test
    void aRelativeVersionWithNoOntologyIsStillRefused() {
        DLESemanticException thrown = assertThrows(DLESemanticException.class,
            () -> parse("@version <3.0>\n\nA ⊑ B\n"));
        assertTrue(thrown.getMessage().contains("@version requires @ontology"),
            thrown.getMessage());
    }

    /** Only the version became resolvable. An identity still has to be absolute. */
    @Test
    void aRelativeOntologyIriIsStillRefused() {
        DLESemanticException thrown = assertThrows(DLESemanticException.class,
            () -> parse("@ontology <my>\n\nA ⊑ B\n"));
        assertTrue(thrown.getMessage().contains("must be an absolute IRI"),
            thrown.getMessage());
    }

    /** Written back in full, so the shorthand does not survive a round trip. */
    @Test
    void theResolvedVersionIsWrittenInFull() throws Exception {
        OWLOntology o = parse("@ontology <http://www.example.com/my>\n@version <3.0>\n\nA ⊑ B\n");
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        o.getOWLOntologyManager().saveOntology(o,
            new org.semanticweb.owlapi.formats.DLESyntaxDocumentFormat(),
            new org.semanticweb.owlapi.io.StreamDocumentTarget(out));
        String written = new String(out.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(written.contains("@version <http://www.example.com/my#3.0>"), written);
        assertEquals(versionOf(o), versionOf(parse(written)), "and reads back the same");
    }
}
