package ru.borisov.console.engine;

import com.github.javaparser.ast.CompilationUnit;
import com.github.javaparser.printer.DefaultPrettyPrinter;
import com.github.javaparser.printer.configuration.DefaultConfigurationOption;
import com.github.javaparser.printer.configuration.DefaultPrinterConfiguration;
import com.github.javaparser.printer.configuration.Indentation;
import com.github.javaparser.printer.lexicalpreservation.LexicalPreservingPrinter;

import java.util.Objects;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

public final class JavaFormattingSupport {

    public record TransformResult<T>(
            boolean applied,
            String rendered,
            T result,
            String fallbackWarning
    ) {
    }

    private final AstHelper ast;
    private final DefaultPrettyPrinter printer;

    public JavaFormattingSupport(AstHelper ast) {
        this.ast = Objects.requireNonNull(ast, "ast must not be null");
        this.printer = createDefaultPrinter();
    }

    public static DefaultPrettyPrinter createDefaultPrinter() {
        DefaultPrinterConfiguration cfg = new DefaultPrinterConfiguration();
        cfg.addOption(new DefaultConfigurationOption(
                DefaultPrinterConfiguration.ConfigOption.INDENTATION,
                new Indentation(Indentation.IndentType.SPACES, 4)));
        return new DefaultPrettyPrinter(cfg);
    }

    public DefaultPrettyPrinter getPrinter() {
        return printer;
    }

    public String print(CompilationUnit cu) {
        Objects.requireNonNull(cu, "cu must not be null");
        return printer.print(cu);
    }

    public <T> TransformResult<T> transform(
            String fileLabel,
            Supplier<CompilationUnit> parser,
            boolean preserveFormatting,
            Function<CompilationUnit, T> mutator) {
        return transform(fileLabel, parser, preserveFormatting, mutator, res -> true);
    }

    public <T> TransformResult<T> transform(
            String fileLabel,
            Supplier<CompilationUnit> parser,
            boolean preserveFormatting,
            Function<CompilationUnit, T> mutator,
            Predicate<T> isApplied) {
        Objects.requireNonNull(fileLabel, "fileLabel must not be null");
        Objects.requireNonNull(parser, "parser must not be null");
        Objects.requireNonNull(mutator, "mutator must not be null");
        Predicate<T> appliedPredicate = isApplied != null ? isApplied : res -> true;

        String fallbackWarning = null;
        if (preserveFormatting) {
            try {
                CompilationUnit lppCu = parser.get();
                LexicalPreservingPrinter.setup(lppCu);
                T res = mutator.apply(lppCu);
                if (!appliedPredicate.test(res)) {
                    return new TransformResult<>(false, null, res, null);
                }
                String rendered = LexicalPreservingPrinter.print(lppCu);
                CompilationUnit reparsed = ast.parseCompilationUnit(rendered, fileLabel + " (LPP verification)");
                if (!printer.print(reparsed).equals(printer.print(lppCu))) {
                    throw new IllegalStateException("LexicalPreservingPrinter output diverged from AST");
                }
                return new TransformResult<>(true, rendered, res, null);
            } catch (RuntimeException ex) {
                fallbackWarning = " [warning: LexicalPreservingPrinter fallback to DefaultPrettyPrinter: "
                        + ex.getMessage() + "]";
            }
        }

        CompilationUnit cu = parser.get();
        T res = mutator.apply(cu);
        if (!appliedPredicate.test(res)) {
            return new TransformResult<>(false, null, res, fallbackWarning);
        }
        return new TransformResult<>(true, printer.print(cu), res, fallbackWarning);
    }
}
