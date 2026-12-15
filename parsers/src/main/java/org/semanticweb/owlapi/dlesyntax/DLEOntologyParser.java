package org.semanticweb.owlapi.dlesyntax;

import javax.annotation.Nullable;
import java.io.IOException;
import java.io.Reader;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.semanticweb.owlapi.formats.DLESyntaxDocumentFormat;
import org.semanticweb.owlapi.io.AbstractOWLParser;
import org.semanticweb.owlapi.io.DocumentSources;
import org.semanticweb.owlapi.io.OWLOntologyDocumentSource;
import org.semanticweb.owlapi.io.OWLOntologyInputSourceException;
import org.semanticweb.owlapi.io.OWLParserException;
import org.semanticweb.owlapi.model.AddImport;
import org.semanticweb.owlapi.model.OWLOntologyManager;
import org.semanticweb.owlapi.model.OWLImportsDeclaration;
import org.semanticweb.owlapi.model.MissingImportHandlingStrategy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.semanticweb.owlapi.model.UnloadableImportException;
import org.semanticweb.owlapi.model.OWLOntologyCreationException;
import org.semanticweb.owlapi.model.AddOntologyAnnotation;
import java.util.ArrayList;
import org.semanticweb.owlapi.model.AxiomType;
import org.semanticweb.owlapi.model.OWLAxiom;
import org.semanticweb.owlapi.model.OWLDataFactory;
import org.semanticweb.owlapi.vocab.OWLRDFVocabulary;
import org.semanticweb.owlapi.model.IRI;
import org.semanticweb.owlapi.model.OWLDocumentFormat;
import org.semanticweb.owlapi.model.OWLDocumentFormatFactory;
import org.semanticweb.owlapi.model.OWLOntology;
import org.semanticweb.owlapi.model.OWLOntologyID;
import org.semanticweb.owlapi.model.OWLOntologyLoaderConfiguration;
import org.semanticweb.owlapi.model.SetOntologyID;

/**
 * Parses a DLE Syntax document and populates an {@link OWLOntology}.
 *
 * <p>The parsing is a two-pass process:
 * <ol>
 *   <li>{@link EntityTypeScanner} — scans the parse tree to classify names as
 *       object properties, data properties, or classes.</li>
 *   <li>{@link DLESyntaxAxiomVisitor} — converts the parse tree to OWLAPI
 *       axioms using the classification from the first pass.</li>
 * </ol>
 */
public class DLEOntologyParser extends AbstractOWLParser {

    private static final Logger LOGGER = LoggerFactory.getLogger(DLEOntologyParser.class);

    /**
     * Where warnings from the parse in progress accumulate, shared by every parser on the
     * call stack.
     *
     * <p>It has to be shared. An imported document is parsed by a parser OWL API creates
     * through its ServiceLoader, which no caller can reach — so a per-instance list reported
     * a failure at the top level and lost the identical failure one level down, which is
     * exactly the class of silence this reporting exists to remove.
     *
     * <p>Thread-local rather than static, so two parses on different threads cannot see each
     * other's warnings, and the outermost parse is the one that owns and clears it.
     */
    private static final ThreadLocal<List<String>> ACTIVE_WARNINGS = new ThreadLocal<>();

    /** Warnings from the last parse this instance began; see {@link #getWarnings()}. */
    private volatile List<String> warnings = java.util.Collections.emptyList();

    private static final long serialVersionUID = 1L;

    /** Creates a new instance of this parser. */
    public DLEOntologyParser() {}

    @Override
    public OWLDocumentFormat parse(OWLOntologyDocumentSource source,
                                   OWLOntology ontology,
                                   OWLOntologyLoaderConfiguration configuration) {
        List<String> outer = ACTIVE_WARNINGS.get();
        List<String> sink = outer != null ? outer : new java.util.ArrayList<>();
        if (outer == null) ACTIVE_WARNINGS.set(sink);
        try {
            Reader reader = DocumentSources.wrapInputAsReader(source, configuration);
            var chars  = CharStreams.fromReader(reader);
            var lexer  = new DLESyntaxLexer(chars);
            var tokens = new CommonTokenStream(lexer);
            var parser = new DLESyntaxParser(tokens);

            // Replace ANTLR's default ConsoleErrorListener with one that throws,
            // so that non-DLE input causes OWLAPI to try the next parser instead
            // of treating an empty parse as a successful load.
            var errorListener = new ThrowingErrorListener();
            lexer.removeErrorListeners();
            lexer.addErrorListener(errorListener);
            parser.removeErrorListeners();
            parser.addErrorListener(errorListener);

            DLESyntaxParser.OntologyContext tree = parser.ontology();

            // Imports are read before the scan, because what they declare decides
            // kinds here. A filler whose datatype is declared in an import is an
            // unknown name otherwise, which reads as a class, which makes its
            // property an object property — and the document then fails hundreds
            // of lines away, complaining about a sub-property axiom.
            //
            // Failures are swallowed: the same imports are declared and loaded
            // below, and that path reports them through the caller's strategy.
            // Reporting here too would say everything twice.
            Set<String> importedDatatypes = readImportedDatatypes(
                ontology.getOWLOntologyManager(), source.getDocumentIRI(), tree);

            // Pass 1 — entity type classification
            EntityTypeScanner scanner = new EntityTypeScanner();
            scanner.useImportedDatatypes(importedDatatypes);
            // Datatype definitions first. A restriction is classified as the scan passes
            // it, so a definition further down the file has to be known before the scan
            // starts or the same document reads two ways depending on the order of its
            // lines — see EntityTypeScanner#collectDatatypeDefinitions.
            scanner.collectDatatypeDefinitions(tree);
            scanner.visit(tree);
            scanner.propagatePropertyTypes();
            // Reject what parses but cannot be expressed in OWL, while the parse
            // tree is still around to report a location.
            scanner.validate();

            // Pass 2 — axiom construction
            // Fill the token stream so hidden comment tokens are available for retrieval.
            tokens.fill();
            DLESyntaxAxiomVisitor visitor = new DLESyntaxAxiomVisitor(
                ontology.getOWLOntologyManager().getOWLDataFactory(),
                scanner.getObjectPropertyNames(),
                scanner.getDataPropertyNames(),
                scanner.getPredicateNames(),
                scanner.getAnnotationPropertyNames(),
                scanner.getPunnedNames(),
                scanner.getDatatypeNames(),
                tokens);
            visitor.useImportedDatatypes(importedDatatypes);
            visitor.useRoleInclusionPairs(scanner.getRoleInclusionPairs());
            visitor.visit(tree);

            // Collected here, not at the end of the parse. Everything below can throw —
            // the identity checks, an import load under a
            // non-silent strategy — and a diagnostic the visitor has already raised is
            // exactly what a reader needs when one of those fails. Reported last, they
            // were dropped on every failing path, which is the silence the shared sink
            // exists to remove.
            visitor.getWarnings().forEach(DLEOntologyParser::warn);

            ontology.getOWLOntologyManager()
                .addAxioms(ontology, new java.util.HashSet<>(visitor.getAxioms()));
            removeImplicitKindAxioms(ontology);

            DefaultLabelAdder.addDefaultLabels(ontology);

            // A comment that belongs to no entity belongs to the document, so it is kept as
            // an ontology annotation and written back at the end. Two kinds: the block after
            // the last statement, and one above a statement that names nothing — a comment
            // heading the file, above `@prefix`, which used to be discarded.
            for (String comment : visitor.getDocumentComments()) {
                ontology.getOWLOntologyManager().applyChange(new AddOntologyAnnotation(ontology,
                    ontology.getOWLOntologyManager().getOWLDataFactory().getOWLAnnotation(
                        ontology.getOWLOntologyManager().getOWLDataFactory()
                            .getOWLAnnotationProperty(DLESyntaxAxiomVisitor.DLE_COMMENT_IRI),
                        ontology.getOWLOntologyManager().getOWLDataFactory()
                            .getOWLLiteral(comment))));
            }

            // Apply the ontology ID. A document that declares no @ontology is anonymous —
            // it does not name itself, and nothing should claim it did.
            //
            // It used to be handed a fixed sentinel IRI instead, the same one for every such
            // document. That was invisible while imports were never followed; once they are,
            // two documents that both omit @ontology collide on it, and most DLe documents
            // omit it. Worse, the sentinel was this project's own published ontology IRI, so
            // a document carrying it could not import the DLe vocabulary.
            IRI ontIRI = visitor.getOntologyIRI();
            IRI verIRI = visitor.getVersionIRI();
            if (ontIRI == null && verIRI != null) {
                // OWL has no such ontology: a version IRI names a version *of* a named
                // ontology, and OWL API rejects the pair outright. Saying so beats inventing
                // an ontology IRI the author never wrote.
                // Positioned at the @version line. The check runs after the parse, so the
                // visitor records where the declaration was — every neighbouring identity
                // refusal names its position, and this one used to say only "—".
                throw new DLESemanticException(
                    "@version requires @ontology: a version identifies a version of a named"
                        + " ontology, so a document declaring a version must name itself",
                    visitor.getVersionLine(), visitor.getVersionColumn());
            }
            verIRI = resolveVersionAgainst(ontIRI, verIRI);
            if (ontIRI != null) {
                ontology.getOWLOntologyManager().applyChange(new SetOntologyID(ontology,
                    new OWLOntologyID(java.util.Optional.of(ontIRI),
                                      java.util.Optional.ofNullable(verIRI))));
            }

            // Apply import declarations.
            OWLOntologyManager manager = ontology.getOWLOntologyManager();
            for (String ref : visitor.getIriImportRefs()) {
                declareAndLoad(manager, ontology,
                    resolveIriImport(source.getDocumentIRI(), ref), configuration);
            }
            for (String ref : visitor.getQuotedImportRefs()) {
                declareAndLoad(manager, ontology,
                    resolveQuotedImport(source.getDocumentIRI(), ref), configuration);
            }


            DLESyntaxDocumentFormat format = new DLESyntaxDocumentFormat();
            visitor.getPrefixes().forEach(format::setPrefix);
            return format;

        } catch (OWLOntologyInputSourceException | IOException e) {
            throw new OWLParserException(e);
        } finally {
            // The outermost parse owns the sink: publish what accumulated, including when
            // this parse failed, so nothing from a previous document survives into the next.
            // "Including when it failed" holds only for warnings already in the sink — which
            // is why the visitor's are added as soon as it has run, not at the end.
            if (outer == null) {
                warnings = List.copyOf(sink);
                ACTIVE_WARNINGS.remove();
            }
        }
    }

    /**
     * Problems from the last parse that did not stop it; see {@link #ACTIVE_WARNINGS}.
     *
     * @return the warnings in the order they were raised, empty if the parse raised none
     */
    public List<String> getWarnings() {
        return warnings;
    }

    @Override
    public OWLDocumentFormatFactory getSupportedFormat() {
        return new org.semanticweb.owlapi.formats.DLESyntaxDocumentFormatFactory();
    }

    /**
     * Schemes OWL API can actually retrieve.
     *
     * <p>Deliberately short. A quoted reference carrying any other scheme is far more likely
     * to be a file whose name happens to contain a colon than an ontology someone can fetch:
     * {@code urn:} and {@code mailto:} say nothing about where to look, and there is no
     * retrieval mechanism for {@code classpath:} or {@code gopher:} — accepting those would
     * only guarantee a reported failure later. Anything unretrievable is therefore read as a
     * path, and {@code @import <iri>} remains the way to name an IRI of any scheme, for the
     * benefit of a caller with an IRI mapper or a catalogue.
     */
    private static final Set<String> RETRIEVABLE_SCHEMES = Set.of("http", "https", "file");

    /** A Windows path: a drive letter, a colon, then a separator. */
    private static final java.util.regex.Pattern WINDOWS_PATH =
        java.util.regex.Pattern.compile("^[A-Za-z]:[\\\\/].*");

    /**
     * Interprets a quoted import reference.
     *
     * <p>An IRI if it parses as one and carries a scheme we can retrieve; a file path
     * otherwise, including whenever it carries no scheme at all. A path is taken
     * <em>literally</em> — no percent-decoding — so a file really named {@code a%20b.dle},
     * or one containing {@code #} or {@code ?}, names itself rather than something else.
     * Reading it literally means percent-<em>encoding</em> it to build the IRI, which is
     * what makes the write side able to hand back the same spelling.
     */
    /**
     * Resolves {@code @import <ref>}: a relative reference against the document, an
     * absolute one as written.
     *
     * <p>An absolute IRI is the escape hatch and is never touched \u2014 it may name a
     * scheme only an IRI mapper or catalogue can retrieve. A <em>relative</em> one is
     * resolved against the document that declares it, as a relative IRI reference is
     * everywhere else in RDF. Handed over as written it named nothing: OWL API has no
     * factory for the bare reference {@code vocab-rdf.dle}, so the import failed with
     * "could not find an appropriate factory" and the declarations it carried were
     * silently absent.
     *
     * <p>The text inside the brackets is already an IRI reference, so unlike the quoted
     * form it is not percent-encoded on the way through; it is resolved as written.
     */
    static IRI resolveIriImport(@Nullable IRI documentIRI, String ref) {
        java.net.URI parsed = tryUri(ref);
        if (parsed == null || parsed.isAbsolute() || documentIRI == null) {
            return IRI.create(ref);
        }
        java.net.URI base = tryUri(documentIRI.toString());
        if (base == null || !base.isAbsolute() || base.isOpaque()) {
            // A string or stream source has no location to resolve against.
            return IRI.create(ref);
        }
        return IRI.create(base.resolve(parsed).toString());
    }

    static IRI resolveQuotedImport(@Nullable IRI documentIRI, String ref) {
        java.net.URI parsed = tryUri(ref);
        if (parsed != null && parsed.getScheme() != null
                && RETRIEVABLE_SCHEMES.contains(
                    parsed.getScheme().toLowerCase(java.util.Locale.ROOT))) {
            return IRI.create(parsed.toString());
        }
        return resolveFilePath(documentIRI, ref);
    }

    /** Turns a file path into an absolute IRI, relative to the declaring document. */
    private static IRI resolveFilePath(@Nullable IRI documentIRI, String path) {
        if (WINDOWS_PATH.matcher(path).matches()) {
            try {
                return IRI.create(
                    new java.net.URI("file", "", "/" + path.replace('\\', '/'), null).toString());
            } catch (java.net.URISyntaxException notAFileUri) {
                // fall through and treat it as an ordinary relative path
            }
        }
        java.net.URI relative = asPath(path);
        if (relative == null) return IRI.create(path);   // nothing legal to build; OWLAPI reports it
        if (documentIRI == null) return IRI.create(relative.toString());
        java.net.URI base = tryUri(documentIRI.toString());
        if (base == null || !base.isAbsolute() || base.isOpaque()) {
            // A string or stream source has no location to resolve against. Leaving the
            // reference relative is more use than resolving it against something arbitrary.
            return IRI.create(relative.toString());
        }
        return IRI.create(base.resolve(relative).toString());
    }

    /**
     * Percent-encodes a file path into a relative URI reference.
     *
     * <p>A path whose first segment contains a colon gets {@code ./} in front: Java does not
     * escape a colon in a path, so {@code a:b.dle} would otherwise come back out as an
     * absolute URI with scheme {@code a}. Every other character the constructor escapes for
     * us, and decoding reverses it exactly — which is the property the writer relies on.
     */
    @Nullable
    private static java.net.URI asPath(String path) {
        String safe = firstSegmentHasColon(path) ? "./" + path : path;
        try {
            return new java.net.URI(null, null, safe, null);
        } catch (java.net.URISyntaxException e) {
            return null;
        }
    }

    /** Whether the part before the first slash contains a colon. */
    static boolean firstSegmentHasColon(String path) {
        int slash = path.indexOf('/');
        String first = slash < 0 ? path : path.substring(0, slash);
        return first.indexOf(':') >= 0;
    }

    @Nullable
    private static java.net.URI tryUri(String text) {
        try {
            return new java.net.URI(text);
        } catch (java.net.URISyntaxException notAUri) {
            return null;
        }
    }

    /**
     * Removes `X ⊑ owl:topObjectProperty` and `X ⊑ owl:topDataProperty`, leaving a
     * declaration in their place.
     *
     * <p>DL has no way to say what kind of thing a name is, so DLe says it with the one
     * statement that is always true of a property: that it is beneath the top property of
     * its kind. That makes the statement a carrier for something the language cannot
     * otherwise express — and every OWL model holds it implicitly anyway, which is why no
     * real document writes it. Turtle never does; functional syntax says the same thing with
     * `Declaration(...)`.
     *
     * <p>So the statement is read as the axiom it is — the scanner takes its kind evidence
     * in pass one, along with the propagation barrier that a stated kind sets — and then
     * removed here, once parsing is complete. What is left is the declaration, which is what
     * the statement meant.
     *
     * <p><b>A declaration, not a deletion.</b> Removing the axiom alone would take the name
     * out of the signature altogether whenever the statement was its only mention, which is
     * exactly the case a declaration-only property arrives as. The declaration is what keeps
     * the name, and its kind.
     *
     * <p><b>`X ⊑ ⊤` is deliberately not touched.</b> It is a tautology too, but
     * `ClassName ⊑ ⊤` is how a class is declared in DL and appears throughout real
     * documents. Only the class side of a pun is consumed, and that happens in the visitor
     * where the pun is visible.
     *
     * <p>The cost, accepted knowingly: a document that states one of these two axioms on
     * purpose loses it. They are tautologies, so nothing is entailed that was not entailed
     * before, and OWL re-derives them. See #32 — specified rather than fixed.
     */
    /**
     * Resolves a relative {@code @version} against the ontology IRI.
     *
     * <p>A version IRI is usually the ontology's own IRI with a version on the end, so
     * writing it out in full repeats the document's identity on the line below where it
     * was just declared. {@code @version <3.0>} and {@code @version "3.0"} say the same
     * thing more briefly.
     *
     * <p>Not RFC 3986 resolution, deliberately. Resolving {@code 3.0} against
     * {@code http://example.com/my} the ordinary way replaces the last path segment and
     * yields {@code http://example.com/3.0} — a sibling of the ontology rather than a
     * version of it, which is never what the shorthand means. So the reference is
     * appended, with a {@code #} inserted when the ontology IRI ends in neither
     * {@code /} nor {@code #}. An author who wants anything else writes the IRI in full,
     * which is still read exactly as given.
     *
     * <p>Absolute versions pass through untouched, and a relative one with no
     * {@code @ontology} to resolve against never reaches here — the check above rejects
     * that pair first, and its message is the one that explains the problem.
     */
    private static IRI resolveVersionAgainst(@Nullable IRI ontologyIRI,
                                             @Nullable IRI versionIRI) {
        // The ontology half of this guard cannot fire today: the check above rejects a
        // version with no ontology before resolution is reached, so no test pins it. It
        // stays because the parameter is @Nullable and the body should not depend on the
        // order of two checks in the caller to avoid dereferencing null.
        if (versionIRI == null || ontologyIRI == null) return versionIRI;
        if (versionIRI.toURI().isAbsolute()) return versionIRI;

        String base = ontologyIRI.toString();
        String ref = versionIRI.toString();
        // A reference that carries its own separator keeps it, and the base keeps its
        // path: only a doubled separator is collapsed, never one of them removed.
        if (ref.startsWith("#") || ref.startsWith("/")) {
            if (base.endsWith(ref.substring(0, 1))) {
                return IRI.create(base + ref.substring(1));
            }
            return IRI.create(base + ref);
        }
        String separator = base.endsWith("/") || base.endsWith("#") ? "" : "#";
        return IRI.create(base + separator + ref);
    }

    private static void removeImplicitKindAxioms(OWLOntology ontology) {
        OWLOntologyManager manager = ontology.getOWLOntologyManager();
        OWLDataFactory df = manager.getOWLDataFactory();
        IRI topObject = OWLRDFVocabulary.OWL_TOP_OBJECT_PROPERTY.getIRI();
        IRI topData = OWLRDFVocabulary.OWL_TOP_DATA_PROPERTY.getIRI();

        List<OWLAxiom> remove = new ArrayList<>();
        List<OWLAxiom> add = new ArrayList<>();

        // Only this ontology's own axioms. An import's contents are its own business, and
        // `axioms()` without Imports.INCLUDED is already local.
        ontology.axioms(AxiomType.SUB_OBJECT_PROPERTY).forEach(axiom -> {
            // Matched on the SUPER-property, which is the whole of it: only top as the
            // super is implicit. The reversed `owl:topObjectProperty ⊑ r` is left alone as
            // a consequence, not by a separate guard — and it means something quite
            // different, since top ⊑ r with the implicit r ⊑ top makes r equivalent to the
            // universal role. Nobody writes that, but the looser formulation this invites
            // — "any sub-property axiom mentioning top" — would strip it.
            if (axiom.getSuperProperty().isAnonymous()
                    || !topObject.equals(axiom.getSuperProperty()
                        .asOWLObjectProperty().getIRI())) {
                return;
            }
            if (axiom.getSubProperty().isAnonymous()) return;
            remove.add(axiom);
            add.add(df.getOWLDeclarationAxiom(axiom.getSubProperty().asOWLObjectProperty()));
        });
        ontology.axioms(AxiomType.SUB_DATA_PROPERTY).forEach(axiom -> {
            if (axiom.getSuperProperty().isAnonymous()
                    || !topData.equals(axiom.getSuperProperty()
                        .asOWLDataProperty().getIRI())) {
                return;
            }
            if (axiom.getSubProperty().isAnonymous()) return;
            remove.add(axiom);
            add.add(df.getOWLDeclarationAxiom(axiom.getSubProperty().asOWLDataProperty()));
        });

        if (remove.isEmpty()) return;
        manager.addAxioms(ontology, new java.util.HashSet<>(add));
        manager.removeAxioms(ontology, new java.util.HashSet<>(remove));
    }

    /** Adds a warning to the parse in progress, wherever on the stack it started. */
    private static void warn(String message) {
        List<String> sink = ACTIVE_WARNINGS.get();
        if (sink != null) sink.add(message);
        LOGGER.warn("{}", message);
    }

    /**
     * Loads what the document imports and returns the datatypes they declare.
     *
     * <p>Only the two forms that can be resolved without a prefix map: {@code <ref>}
     * and {@code "ref"}. {@code iriRef} also admits a prefixed name, which needs the
     * prefixes this document declares, and those are not collected until the scan. No
     * such import has been seen; one would load below as before, informing nothing.
     */
    private static Set<String> readImportedDatatypes(OWLOntologyManager manager,
                                                     @Nullable IRI documentIRI,
                                                     DLESyntaxParser.OntologyContext tree) {
        Set<String> datatypes = new HashSet<>();
        for (DLESyntaxParser.ImportDeclContext ctx : tree.importDecl()) {
            IRI target = importTarget(documentIRI, ctx);
            if (target == null) continue;
            try {
                OWLOntology imported =
                    manager.loadOntologyFromOntologyDocument(target);
                imported.datatypesInSignature(org.semanticweb.owlapi.model.parameters
                        .Imports.INCLUDED)
                    .forEach(d -> datatypes.add(d.getIRI().toString()));
            } catch (OWLOntologyCreationException | RuntimeException reportedBelow) {
                // Deliberately silent here; see the call site.
            }
        }
        return datatypes;
    }

    /** The document an import names, or null if it needs a prefix map to resolve. */
    @Nullable
    private static IRI importTarget(@Nullable IRI documentIRI,
                                    DLESyntaxParser.ImportDeclContext ctx) {
        if (ctx.STRING() != null) {
            String ref = ctx.STRING().getText();
            // A tag is refused during the scan, with a location to report it at.
            if (ref.lastIndexOf('"') < ref.length() - 1) return null;
            return resolveQuotedImport(documentIRI, DLESyntaxAxiomVisitor.unquote(ref));
        }
        if (ctx.iriRef() != null && ctx.iriRef().IRI() != null) {
            String raw = ctx.iriRef().IRI().getText();
            return resolveIriImport(documentIRI, raw.substring(1, raw.length() - 1));
        }
        return null;
    }

    /** Records an import declaration and asks the manager to follow it. */
    private void declareAndLoad(OWLOntologyManager manager, OWLOntology ontology, IRI importIRI,
                                OWLOntologyLoaderConfiguration configuration) {
        OWLImportsDeclaration declaration =
            manager.getOWLDataFactory().getOWLImportsDeclaration(importIRI);
        manager.applyChange(new AddImport(ontology, declaration));
        loadImport(manager, declaration, configuration);
    }

    /**
     * Asks the manager to load an import, honouring the caller's missing-import strategy.
     *
     * <p>The manager reports a missing document by throwing {@code OWLOntologyCreationException},
     * which it catches itself and routes through the strategy. But a reference it can find no
     * factory for, or a fault inside the imported document's own parse, arrives as a
     * <em>RuntimeException</em> — outside that handling entirely, so {@code SILENT} was
     * bypassed and one unreadable import took the whole document down.
     *
     * <p>So a runtime failure is caught and routed through the strategy by hand. Under
     * anything but {@code SILENT} it is rethrown as {@code UnloadableImportException}, which
     * is the type the strategy documents and which carries the declaration that failed —
     * rethrowing the original left a caller's {@code catch (UnloadableImportException)}
     * unreached.
     */
    private void loadImport(OWLOntologyManager manager, OWLImportsDeclaration declaration,
                            OWLOntologyLoaderConfiguration configuration) {
        try {
            manager.makeLoadImportRequest(declaration, configuration);
        } catch (UnloadableImportException alreadyRouted) {
            throw alreadyRouted;
        } catch (RuntimeException e) {
            if (configuration.getMissingImportHandlingStrategy()
                    != MissingImportHandlingStrategy.SILENT) {
                throw new UnloadableImportException(
                    new OWLOntologyCreationException(describe(e), e), declaration);
            }
            // Not only the axioms are lost. What an import declares decides kinds
            // here — a datatype it declares is an unknown name without it, which
            // reads as a class and makes every property ranged on it an object
            // property. So the document may be read differently, and the place it
            // then goes wrong is usually nowhere near the import.
            warn("could not load import <" + declaration.getIRI() + ">: " + describe(e)
                + ". Names it declares are unknown here, so kinds inferred from them"
                + " may be wrong — a datatype reads as a class, and a data property"
                + " ranged on it reads as an object property.");
        }
    }

    /** A message for an exception that may not have one. */
    private static String describe(Throwable t) {
        String message = t.getMessage();
        return message != null ? message : t.getClass().getSimpleName();
    }

    /** Converts any ANTLR syntax error into an OWLParserException. */
    private static class ThrowingErrorListener extends BaseErrorListener {
        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol,
                                int line, int charPositionInLine,
                                String msg, RecognitionException e) {
            throw new OWLParserException("DLE syntax error at " + line + ":" + charPositionInLine
                + " — " + msg + hintFor(offendingSymbol));
        }

        /**
         * A leading colon is a name only for a digit-initial local part, so {@code :Dog}
         * fails where {@code :762705008} parses. ANTLR reports it as an unexpected ':' and
         * lists the token names, which does not explain the asymmetry.
         */
        private String hintFor(Object offendingSymbol) {
            if (!(offendingSymbol instanceof Token)) return "";
            String text = ((Token) offendingSymbol).getText();

            // A bare number where a name belongs. This is the error a document written by
            // an older version produces — it emitted the local part with no prefix — and it
            // is the one worth explaining, because the fix is not in the reader.
            if (!text.isEmpty() && text.charAt(0) >= '0' && text.charAt(0) <= '9') {
                return ". A name cannot begin with a digit unless it is prefixed: write"
                    + " :" + text + " for the default namespace, or use a declared prefix."
                    + " A document written before that form existed will have the bare"
                    + " spelling here";
            }
            // A lone colon where a name belongs. Only a digit may follow it, so this is
            // most often `:Something` written by hand.
            if (":".equals(text)) {
                return ". A leading ':' names the default namespace only when the local part"
                    + " begins with a digit — a digit-initial name has no other spelling."
                    + " Write any other name in the default namespace bare, without the"
                    + " colon";
            }
            return "";
        }
    }
}
