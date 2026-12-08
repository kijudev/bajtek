import java.io.IOException;
import java.nio.charset.StandardCharsets;

// >------------------------------------------------------------- Pipeline Types

// Every stage of the compiler, in order: tokens, S-expressions, the typed AST, resolved
// declarations, monomorphized instances and their wire layout. Each stage holds only what the
// next one needs; the passes that turn one into the next follow below.

// >--------------------------------------------------------------------- Tokens

enum TokenKind {
    PARENL,
    PARENR,
    SYMBOL,
    NUMBER,
    STRING,
    EOF,
}

record TokenPos(int line, int column) {}

record Token(TokenKind kind, String text, TokenPos pos) {}

// >-------------------------------------------------------------- S-expressions

sealed interface Expr permits AtomExpr, NumberExpr, StringExpr, ListExpr {
    TokenPos pos();
}

record AtomExpr(String name, TokenPos pos) implements Expr {}

record NumberExpr(int value, TokenPos pos) implements Expr {}

record StringExpr(String value, TokenPos pos) implements Expr {}

record ListExpr(List<Expr> items, TokenPos pos) implements Expr {
    ListExpr {
        items = List.copyOf(items);
    }
}

// >------------------------------------------------------------------------ Ast

// The schema as it is written, one module per file.
interface Ast {
    record Module(
        String name,
        String file,
        List<Import> imports,
        List<Declaration> declarations,
        TokenPos pos
    ) {}

    // An open import brings the module's declarations into scope unqualified.
    record Import(String module, boolean open, TokenPos pos) {}

    sealed interface Declaration permits Alias, Native, Struct, Union {
        String name();

        List<String> params();

        TokenPos pos();
    }

    record Alias(
        String name,
        List<String> params,
        Type target,
        TokenPos pos
    ) implements Declaration {}

    // Written (type name (bytes N) (#native kind)): N bytes that codegen maps to a native type.
    record Native(
        String name,
        List<String> params,
        String kind,
        Type size,
        TokenPos pos
    ) implements Declaration {}

    record Struct(
        String name,
        List<String> params,
        List<Field> fields,
        TokenPos pos
    ) implements Declaration {}

    record Field(String name, Type type, TokenPos pos) {}

    record Union(
        String name,
        List<String> params,
        List<Variant> variants,
        TokenPos pos
    ) implements Declaration {}

    record Variant(String name, Type type, TokenPos pos) {}

    sealed interface Type permits Ref, Number, Bytes, Bits, Array, Slice {
        TokenPos pos();
    }

    // The name as written: a declaration or type parameter `foo`, or qualified `module/foo`.
    record Ref(String name, List<Type> args, TokenPos pos) implements Type {}

    // A type-level number, e.g. an array length: (array u32 4) or (numarray 4).
    record Number(int value, TokenPos pos) implements Type {}

    // The size is a number or a type parameter, e.g. (bytes 4) or (bytes N).
    record Bytes(Type size, TokenPos pos) implements Type {}

    record Bits(Type size, TokenPos pos) implements Type {}

    record Array(Type element, Type size, TokenPos pos) implements Type {}

    record Slice(Type element, Type size, TokenPos pos) implements Type {}
}

// >------------------------------------------------------------------- Resolved

// The canonical name of a declaration, written `module/name`.
record CanonicalName(String module, String name) {
    @Override
    public String toString() {
        return module + "/" + name;
    }
}

// Every name bound to its declaration. Declarations of all modules are in one table, in load
// order, so dependencies come before the modules that import them.
interface Resolved {
    record Program(
        SequencedMap<String, Module> modules,
        SequencedMap<CanonicalName, Declaration> declarations
    ) {}

    record Module(String name, String file) {}

    sealed interface Declaration permits Alias, Native, Struct, Union {
        CanonicalName name();

        List<String> params();

        TokenPos pos();
    }

    record Alias(
        CanonicalName name,
        List<String> params,
        Type target,
        TokenPos pos
    ) implements Declaration {}

    record Native(
        CanonicalName name,
        List<String> params,
        String kind,
        Type size,
        TokenPos pos
    ) implements Declaration {}

    record Struct(
        CanonicalName name,
        List<String> params,
        List<Field> fields,
        TokenPos pos
    ) implements Declaration {}

    record Field(String name, Type type, TokenPos pos) {}

    // The tag is always the prelude's u8 for now, but may become configurable.
    record Union(
        CanonicalName name,
        List<String> params,
        List<Variant> variants,
        Type tag,
        TokenPos pos
    ) implements Declaration {}

    record Variant(String name, Type type, TokenPos pos) {}

    sealed interface Type
        permits Ref, Param, Number, Bytes, Bits, Array, Slice
    {
        TokenPos pos();
    }

    record Ref(
        CanonicalName name,
        List<Type> args,
        TokenPos pos
    ) implements Type {}

    // A reference to a type parameter of the enclosing declaration.
    record Param(String name, TokenPos pos) implements Type {}

    record Number(int value, TokenPos pos) implements Type {}

    // The size is a Number or a Param of number kind.
    record Bytes(Type size, TokenPos pos) implements Type {}

    record Bits(Type size, TokenPos pos) implements Type {}

    record Array(Type element, Type size, TokenPos pos) implements Type {}

    record Slice(Type element, Type size, TokenPos pos) implements Type {}
}

// >----------------------------------------------------------------------- Mono

// Every declaration instantiated with concrete arguments: no parameters are left.
interface Mono {
    sealed interface Arg permits Type, Number {}

    sealed interface Type extends Arg permits Ref, Bytes, Bits, Array, Slice {}

    record Number(int value) implements Arg {}

    record Instance(CanonicalName name, List<Arg> args) {
        public Instance {
            args = List.copyOf(args);
        }
    }

    record Ref(Instance instance) implements Type {}

    record Bytes(int size) implements Type {}

    record Bits(int size) implements Type {}

    record Array(Type element, int length) implements Type {}

    record Slice(Type element, Type length) implements Type {}

    // Positions are gone: every error about the schema is reported by an earlier stage.
    sealed interface Declaration permits Alias, Native, Struct, Union {
        Instance instance();
    }

    record Alias(Instance instance, Type target) implements Declaration {}

    record Native(
        Instance instance,
        String kind,
        int size
    ) implements Declaration {}

    record Struct(
        Instance instance,
        List<Field> fields
    ) implements Declaration {}

    record Field(String name, Type type) {}

    record Union(
        Instance instance,
        List<Variant> variants,
        Type tag
    ) implements Declaration {}

    record Variant(String name, Type type) {}

    // Every instance used by the schema, each after the instances it refers to unless they
    // refer back to it.
    record Program(SequencedMap<Instance, Declaration> declarations) {}
}

// >--------------------------------------------------------------------- Layout

// How every instance is laid out on the wire: values are written in order with no padding, so a
// layout is just a size. A (bits N) takes whole bytes, a slice is its length followed by its
// elements, and a union is its tag followed by the active variant.
interface Layout {
    // A value takes exactly `min` bytes when the size is fixed, otherwise at least `min` bytes.
    record Size(long min, boolean fixed) {
        @Override
        public String toString() {
            return fixed ? Long.toString(min) : min + "+";
        }
    }

    record Program(SequencedMap<Mono.Instance, Size> sizes) {
        // The fewest bytes a value of the type takes on the wire.
        long min(Mono.Type type) {
            return switch (type) {
                case Mono.Ref r -> sizes.get(r.instance()).min();
                case Mono.Bytes b -> b.size();
                case Mono.Bits b -> (b.size() + 7L) / 8;
                case Mono.Array a -> min(a.element()) * a.length();
                case Mono.Slice s -> min(s.length());
            };
        }
    }
}

// >---------------------------------------------------------------------- Lexer

final class SyntaxError extends RuntimeException {

    private final String file;
    private final int line, column;

    private SyntaxError(String file, String message, int line, int column) {
        super(message);
        this.file = file;
        this.line = line;
        this.column = column;
    }

    SyntaxError(String message, int line, int column) {
        this(null, message, line, column);
    }

    SyntaxError(Token token, String message) {
        this(message, token.pos().line(), token.pos().column());
    }

    SyntaxError(String message, TokenPos pos) {
        this(message, pos.line(), pos.column());
    }

    // Attaches the file the error occurred in, unless an inner file already claimed it.
    SyntaxError inFile(String file) {
        return this.file != null
            ? this
            : new SyntaxError(file, super.getMessage(), line, column);
    }

    @Override
    public String getMessage() {
        var location = line + ":" + column + ": " + super.getMessage();
        return file != null ? file + ":" + location : location;
    }
}

final class Lexer {

    private final String source;
    private int pos = 0,
        line = 1,
        column = 1;

    Lexer(String source) {
        this.source = source;
    }

    private boolean isAtEnd() {
        return pos >= source.length();
    }

    private char peek() {
        return isAtEnd() ? '\0' : source.charAt(pos);
    }

    private char peekNext() {
        return pos + 1 >= source.length() ? '\0' : source.charAt(pos + 1);
    }

    private char advance() {
        char c = peek();
        pos++;

        if (c == '\n') {
            line++;
            column = 1;
        } else {
            column++;
        }

        return c;
    }

    private static boolean isSymbolicChar(char c) {
        return Character.isLetterOrDigit(c) || "-._#?/".indexOf(c) >= 0;
    }

    private boolean atCommentOpen() {
        return peek() == '(' && peekNext() == '*';
    }

    private boolean atCommentClose() {
        return peek() == '*' && peekNext() == ')';
    }

    // Comments are (* ... *) and may nest.
    private void skipComment() {
        int l = line;
        int c = column;
        int depth = 0;

        do {
            if (isAtEnd()) {
                throw new SyntaxError("unterminated comment", l, c);
            }

            if (atCommentOpen()) {
                advance();
                advance();
                depth++;
            } else if (atCommentClose()) {
                advance();
                advance();
                depth--;
            } else {
                advance();
            }
        } while (depth > 0);
    }

    private void skipWhitespaceAndComments() {
        while (!isAtEnd()) {
            if (Character.isWhitespace(peek())) {
                advance();
            } else if (atCommentOpen()) {
                skipComment();
            } else {
                return;
            }
        }
    }

    private String lexString(int l, int c) {
        var sb = new StringBuilder();

        while (true) {
            if (isAtEnd() || peek() == '\n') {
                throw new SyntaxError("unterminated string", l, c);
            }

            char ch = advance();

            if (ch == '"') {
                return sb.toString();
            }

            if (ch != '\\') {
                sb.append(ch);
                continue;
            }

            int el = line;
            int ec = column - 1;

            if (isAtEnd()) {
                throw new SyntaxError("unterminated string", l, c);
            }

            sb.append(
                switch (advance()) {
                    case 'n' -> '\n';
                    case 't' -> '\t';
                    case '"' -> '"';
                    case '\\' -> '\\';
                    default -> throw new SyntaxError(
                        "unknown escape sequence",
                        el,
                        ec
                    );
                }
            );
        }
    }

    List<Token> lex() {
        var out = new ArrayList<Token>();

        while (true) {
            skipWhitespaceAndComments();
            int l = line;
            int c = column;
            int start = pos;

            if (isAtEnd()) {
                out.add(new Token(TokenKind.EOF, "", new TokenPos(l, c)));
                return out;
            }

            char ch = advance();

            if (ch == '"') {
                out.add(
                    new Token(
                        TokenKind.STRING,
                        lexString(l, c),
                        new TokenPos(l, c)
                    )
                );
                continue;
            }

            TokenKind kind = switch (ch) {
                case '(' -> TokenKind.PARENL;
                case ')' -> TokenKind.PARENR;
                default -> {
                    if (Character.isDigit(ch)) {
                        while (Character.isDigit(peek())) {
                            advance();
                        }

                        yield TokenKind.NUMBER;
                    }

                    if (isSymbolicChar(ch)) {
                        while (isSymbolicChar(peek())) {
                            advance();
                        }

                        yield TokenKind.SYMBOL;
                    }

                    throw new SyntaxError("unexpected character", l, c);
                }
            };

            out.add(
                new Token(
                    kind,
                    source.substring(start, pos),
                    new TokenPos(l, c)
                )
            );
        }
    }
}

// >-------------------------------------------------------- S-expression Parser

String exprToString(Expr expr) {
    return switch (expr) {
        case AtomExpr a -> "'" + a.name();
        case NumberExpr n -> "$" + Integer.toString(n.value());
        case StringExpr s -> "\"" +
            s
                .value()
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\t", "\\t") +
            "\"";
        case ListExpr s -> s.items()
            .stream()
            .map(x -> exprToString(x))
            .collect(Collectors.joining(" ", "(", ")"));
    };
}

final class Parser {

    private final List<Token> tokens;
    private int pos = 0;

    Parser(List<Token> tokens) {
        this.tokens = tokens;
    }

    private Token peek() {
        return tokens.get(pos);
    }

    private Token advance() {
        var token = peek();
        pos++;
        return token;
    }

    // A file is exactly one expression followed by end of input.
    Expr parseFile() {
        var expr = parse();
        var t = peek();

        if (t.kind() != TokenKind.EOF) {
            throw new SyntaxError(t, "expected end of input");
        }

        return expr;
    }

    Expr parse() {
        var t = advance();

        return switch (t.kind()) {
            case NUMBER -> new NumberExpr(Integer.parseInt(t.text()), t.pos());
            case SYMBOL -> new AtomExpr(t.text(), t.pos());
            case STRING -> new StringExpr(t.text(), t.pos());
            case PARENL -> {
                var items = new ArrayList<Expr>();

                while (peek().kind() != TokenKind.PARENR) {
                    items.add(parse());
                }

                advance();
                yield new ListExpr(items, t.pos());
            }
            case PARENR -> throw new SyntaxError(t, "unexpected ')'");
            case EOF -> throw new SyntaxError(t, "unexpected end of input");
        };
    }
}

// >---------------------------------------------------------------- Elaboration

Ast.Module elaborateModule(Expr expr, String file) throws SyntaxError {
    if (!(expr instanceof ListExpr list) || list.items().size() < 3) {
        throw new SyntaxError("invalid module", expr.pos());
    }

    var first = list.items().get(0);
    var second = list.items().get(1);
    var third = list.items().get(2);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid module", first.pos());
    }

    if (!firstAtom.name().equals("module")) {
        throw new SyntaxError("invalid module", first.pos());
    }

    if (!(second instanceof AtomExpr name)) {
        throw new SyntaxError("invalid module name", second.pos());
    }

    if (!(third instanceof ListExpr thirdList)) {
        throw new SyntaxError("invalid module", third.pos());
    }

    // Imports have to come before declarations.
    var imports = new ArrayList<Ast.Import>();
    var declarations = new ArrayList<Ast.Declaration>();

    for (var item : thirdList.items()) {
        if (
            item instanceof ListExpr itemList &&
            !itemList.items().isEmpty() &&
            itemList.items().get(0) instanceof AtomExpr keyword &&
            keyword.name().equals("import")
        ) {
            if (!declarations.isEmpty()) {
                throw new SyntaxError(
                    "import must come before declarations",
                    item.pos()
                );
            }

            imports.add(elaborateImport(itemList));
        } else {
            declarations.add(elaborateDeclaration(item));
        }
    }

    elaborateDirectives(list, 3, "a module");

    return new Ast.Module(name.name(), file, imports, declarations, list.pos());
}

Ast.Import elaborateImport(ListExpr list) throws SyntaxError {
    if (list.items().size() < 2) {
        throw new SyntaxError("invalid import", list.pos());
    }

    var first = list.items().get(0);
    var second = list.items().get(1);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid import", first.pos());
    }

    if (!firstAtom.name().equals("import")) {
        throw new SyntaxError("invalid import", first.pos());
    }

    if (!(second instanceof AtomExpr module)) {
        throw new SyntaxError("invalid import", second.pos());
    }

    var directives = elaborateDirectives(list, 2, "an import", "#open");
    var open = directives.containsKey("#open");

    if (open && !(directives.get("#open") instanceof AtomExpr)) {
        throw new SyntaxError(
            "invalid directive",
            directives.get("#open").pos()
        );
    }

    return new Ast.Import(module.name(), open, list.pos());
}

Ast.Declaration elaborateDeclaration(Expr expr) throws SyntaxError {
    if (
        !(expr instanceof ListExpr list) ||
        list.items().isEmpty() ||
        !(list.items().get(0) instanceof AtomExpr keyword)
    ) {
        throw new SyntaxError("invalid declaration", expr.pos());
    }

    return switch (keyword.name()) {
        case "type" -> elaborateAlias(list);
        case "struct" -> elaborateStruct(list);
        case "union" -> elaborateUnion(list);
        default -> throw new SyntaxError("invalid declaration", keyword.pos());
    };
}

record DeclarationHead(String name, List<String> params) {}

// Either a bare name `foo` or a name with params `(foo T N)`.
DeclarationHead elaborateDeclarationHead(Expr expr) throws SyntaxError {
    return switch (expr) {
        case AtomExpr atom -> new DeclarationHead(atom.name(), List.of());
        case ListExpr list -> {
            if (list.items().isEmpty()) {
                throw new SyntaxError("invalid declaration name", list.pos());
            }

            var params = new ArrayList<String>();
            for (var item : list.items()) {
                if (!(item instanceof AtomExpr atom)) {
                    throw new SyntaxError(
                        "invalid declaration name",
                        item.pos()
                    );
                }

                params.add(atom.name());
            }

            var name = params.removeFirst();
            yield new DeclarationHead(name, params);
        }
        default -> throw new SyntaxError(
            "invalid declaration name",
            expr.pos()
        );
    };
}

static final Set<String> DIRECTIVES = Set.of("#native", "#open");

// The items after a form's fixed part are its directives, `#name` or `(#name args...)`. Each form
// allows only some of them, each at most once; they are returned by name for the form to read.
Map<String, Expr> elaborateDirectives(
    ListExpr list,
    int from,
    String form,
    String... allowed
) throws SyntaxError {
    var directives = new HashMap<String, Expr>();

    for (int i = from; i < list.items().size(); i++) {
        var item = list.items().get(i);
        var head =
            item instanceof ListExpr l && !l.items().isEmpty()
                ? l.items().getFirst()
                : item;

        if (
            !(head instanceof AtomExpr name) ||
            !DIRECTIVES.contains(name.name())
        ) {
            throw new SyntaxError("invalid directive", item.pos());
        }

        if (!List.of(allowed).contains(name.name())) {
            throw new SyntaxError(
                "'" + name.name() + "' is not allowed on " + form,
                item.pos()
            );
        }

        if (directives.putIfAbsent(name.name(), item) != null) {
            throw new SyntaxError(
                "duplicate '" + name.name() + "'",
                item.pos()
            );
        }
    }

    return directives;
}

Ast.Declaration elaborateAlias(ListExpr list) throws SyntaxError {
    if (list.items().size() < 3) {
        throw new SyntaxError("invalid type", list.pos());
    }

    var first = list.items().get(0);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid type", first.pos());
    }

    if (!firstAtom.name().equals("type")) {
        throw new SyntaxError("invalid type", first.pos());
    }

    var head = elaborateDeclarationHead(list.items().get(1));
    var target = elaborateType(list.items().get(2));
    var directives = elaborateDirectives(list, 3, "a type", "#native");

    if (!directives.containsKey("#native")) {
        return new Ast.Alias(head.name(), head.params(), target, list.pos());
    }

    if (
        !(directives.get("#native") instanceof ListExpr nativeList) ||
        nativeList.items().size() != 2 ||
        !(nativeList.items().get(1) instanceof AtomExpr kind)
    ) {
        throw new SyntaxError(
            "invalid directive",
            directives.get("#native").pos()
        );
    }

    if (!(target instanceof Ast.Bytes bytes)) {
        throw new SyntaxError(
            "'" + head.name() + "' is #native, so it has to be (bytes N)",
            target.pos()
        );
    }

    return new Ast.Native(
        head.name(),
        head.params(),
        kind.name(),
        bytes.size(),
        list.pos()
    );
}

Ast.Struct elaborateStruct(ListExpr list) throws SyntaxError {
    if (list.items().size() < 3) {
        throw new SyntaxError("invalid struct", list.pos());
    }

    var first = list.items().get(0);
    var third = list.items().get(2);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid struct", first.pos());
    }

    if (!firstAtom.name().equals("struct")) {
        throw new SyntaxError("invalid struct", first.pos());
    }

    var head = elaborateDeclarationHead(list.items().get(1));

    if (!(third instanceof ListExpr thirdList)) {
        throw new SyntaxError("invalid struct", third.pos());
    }

    var fields = new ArrayList<Ast.Field>();
    for (var item : thirdList.items()) {
        if (!(item instanceof ListExpr fieldList)) {
            throw new SyntaxError("invalid struct field", item.pos());
        }

        var field = elaborateStructField(fieldList);
        fields.add(field);
    }

    elaborateDirectives(list, 3, "a struct");

    return new Ast.Struct(head.name(), head.params(), fields, list.pos());
}

Ast.Field elaborateStructField(ListExpr list) throws SyntaxError {
    if (list.items().size() < 2) {
        throw new SyntaxError("invalid struct field", list.pos());
    }

    var first = list.items().get(0);
    var second = list.items().get(1);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid struct field", first.pos());
    }

    var name = firstAtom.name();
    var type = elaborateType(second);
    elaborateDirectives(list, 2, "a struct field");

    return new Ast.Field(name, type, list.pos());
}

Ast.Union elaborateUnion(ListExpr list) throws SyntaxError {
    if (list.items().size() < 3) {
        throw new SyntaxError("invalid union", list.pos());
    }

    var first = list.items().get(0);
    var third = list.items().get(2);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid union", first.pos());
    }

    if (!firstAtom.name().equals("union")) {
        throw new SyntaxError("invalid union", first.pos());
    }

    var head = elaborateDeclarationHead(list.items().get(1));

    if (!(third instanceof ListExpr thirdList)) {
        throw new SyntaxError("invalid union", third.pos());
    }

    var variants = new ArrayList<Ast.Variant>();
    for (var item : thirdList.items()) {
        if (!(item instanceof ListExpr variantList)) {
            throw new SyntaxError("invalid union variant", item.pos());
        }

        var variant = elaborateUnionVariant(variantList);
        variants.add(variant);
    }

    elaborateDirectives(list, 3, "a union");

    return new Ast.Union(head.name(), head.params(), variants, list.pos());
}

Ast.Variant elaborateUnionVariant(ListExpr list) throws SyntaxError {
    if (list.items().size() < 2) {
        throw new SyntaxError("invalid union variant", list.pos());
    }

    var first = list.items().get(0);
    var second = list.items().get(1);

    if (!(first instanceof AtomExpr firstAtom)) {
        throw new SyntaxError("invalid union variant", first.pos());
    }

    var name = firstAtom.name();
    var type = elaborateType(second);
    elaborateDirectives(list, 2, "a union variant");

    return new Ast.Variant(name, type, list.pos());
}

Ast.Type elaborateType(Expr expr) throws SyntaxError {
    return switch (expr) {
        case AtomExpr atom -> new Ast.Ref(atom.name(), List.of(), atom.pos());
        case NumberExpr number -> new Ast.Number(number.value(), number.pos());
        case ListExpr list -> {
            if (list.items().size() < 2) {
                throw new SyntaxError("invalid type", list.pos());
            }

            var first = list.items().get(0);
            var second = list.items().get(1);

            if (!(first instanceof AtomExpr type)) {
                throw new SyntaxError("invalid type", first.pos());
            }

            yield switch (type.name()) {
                case "bytes" -> {
                    if (list.items().size() != 2) {
                        throw new SyntaxError("invalid type", list.pos());
                    }

                    yield new Ast.Bytes(elaborateType(second), list.pos());
                }
                case "bits" -> {
                    if (list.items().size() != 2) {
                        throw new SyntaxError("invalid type", list.pos());
                    }

                    yield new Ast.Bits(elaborateType(second), list.pos());
                }
                case "array" -> {
                    if (list.items().size() != 3) {
                        throw new SyntaxError("invalid type", list.pos());
                    }

                    var element = elaborateType(list.items().get(1));
                    var size = elaborateType(list.items().get(2));

                    yield new Ast.Array(element, size, list.pos());
                }
                case "slice" -> {
                    if (list.items().size() != 3) {
                        throw new SyntaxError("invalid type", list.pos());
                    }

                    var element = elaborateType(list.items().get(1));
                    var size = elaborateType(list.items().get(2));

                    yield new Ast.Slice(element, size, list.pos());
                }
                default -> {
                    var args = new ArrayList<Ast.Type>();

                    for (int i = 1; i < list.items().size(); i++) {
                        args.add(elaborateType(list.items().get(i)));
                    }

                    yield new Ast.Ref(type.name(), args, list.pos());
                }
            };
        }
        default -> throw new SyntaxError("invalid type", expr.pos());
    };
}

// >-------------------------------------------------------------- Module Loader

final class ModuleLoader {

    static final String PRELUDE = "prelude";

    private final Path directory;
    private final Set<String> loaded = new HashSet<>();
    private final List<String> stack = new ArrayList<>();
    private final List<Ast.Module> order = new ArrayList<>();

    ModuleLoader(Path directory) {
        this.directory = directory;
    }

    List<Ast.Module> loadFile(Path file) throws IOException {
        var fileName = file.getFileName().toString();
        var name = fileName.endsWith(".bajt")
            ? fileName.substring(0, fileName.length() - 5)
            : null;
        load(Files.readString(file), file.toString(), name);
        return order;
    }

    List<Ast.Module> loadSource(
        String source,
        String sourceName
    ) throws IOException {
        load(source, sourceName, null);
        return order;
    }

    private Path resolvePath(String name) {
        return directory.resolve(name + ".bajt");
    }

    private void load(
        String source,
        String sourceName,
        String expectedName
    ) throws IOException {
        Ast.Module module;

        try {
            module = elaborateModule(
                new Parser(new Lexer(source).lex()).parseFile(),
                sourceName
            );

            if (expectedName != null && !module.name().equals(expectedName)) {
                throw new SyntaxError(
                    "module '" +
                        module.name() +
                        "' must be in file " +
                        module.name() +
                        ".bajt",
                    module.pos()
                );
            }

            module = withPrelude(module);
            stack.add(module.name());

            for (var imp : module.imports()) {
                loadImport(imp);
            }
        } catch (SyntaxError e) {
            throw e.inFile(sourceName);
        }

        stack.removeLast();
        loaded.add(module.name());
        order.add(module);
    }

    // Every module except the prelude itself gets an implicit (import prelude #open). An explicit
    // import of the prelude is left as written.
    private static Ast.Module withPrelude(Ast.Module module) {
        if (
            module.name().equals(PRELUDE) ||
            module
                .imports()
                .stream()
                .anyMatch(imp -> imp.module().equals(PRELUDE))
        ) {
            return module;
        }

        var prelude = new Ast.Import(PRELUDE, true, module.pos());

        var imports = new ArrayList<Ast.Import>();
        imports.add(prelude);
        imports.addAll(module.imports());

        return new Ast.Module(
            module.name(),
            module.file(),
            imports,
            module.declarations(),
            module.pos()
        );
    }

    private void loadImport(Ast.Import imp) throws IOException {
        var name = imp.module();

        if (loaded.contains(name)) {
            return;
        }

        if (stack.contains(name)) {
            var cycle = new ArrayList<>(
                stack.subList(stack.indexOf(name), stack.size())
            );
            cycle.add(name);
            throw new SyntaxError(
                "import cycle: " + String.join(" -> ", cycle),
                imp.pos()
            );
        }

        var file = resolvePath(name);

        if (!Files.isRegularFile(file)) {
            throw new SyntaxError(
                "module '" + name + "' not found (looked for " + file + ")",
                imp.pos()
            );
        }

        load(Files.readString(file), file.toString(), name);
    }
}

// >---------------------------------------------------------- Symbol Resolution

record Scope(
    CanonicalName self,
    Set<String> imported,
    Map<String, CanonicalName> names,
    Set<String> params
) {}

final class Resolver {

    static final Set<String> reserved = Set.of(
        "bytes",
        "bits",
        "array",
        "slice"
    );

    private final Map<String, Ast.Module> modules = new HashMap<>();
    private final Map<CanonicalName, Ast.Declaration> declarations =
        new HashMap<>();

    Resolved.Program resolve(List<Ast.Module> input) {
        for (var module : input) {
            try {
                collect(module);
            } catch (SyntaxError e) {
                throw e.inFile(module.file());
            }
        }

        var resolvedModules = new LinkedHashMap<String, Resolved.Module>();
        var resolved = new LinkedHashMap<CanonicalName, Resolved.Declaration>();

        for (var module : input) {
            resolvedModules.put(
                module.name(),
                new Resolved.Module(module.name(), module.file())
            );

            try {
                for (var decl : resolveModule(module)) {
                    resolved.put(decl.name(), decl);
                }
            } catch (SyntaxError error) {
                throw error.inFile(module.file());
            }
        }

        return new Resolved.Program(resolvedModules, resolved);
    }

    private void collect(Ast.Module module) {
        modules.put(module.name(), module);

        for (var decl : module.declarations()) {
            checkName(decl.name(), decl.pos());

            var canonical = new CanonicalName(module.name(), decl.name());

            if (declarations.putIfAbsent(canonical, decl) != null) {
                throw new SyntaxError(
                    "duplicate declaration '" + decl.name() + "'",
                    decl.pos()
                );
            }
        }
    }

    private void checkName(String name, TokenPos pos) {
        if (reserved.contains(name)) {
            throw new SyntaxError("'" + name + "' is a reserved name", pos);
        }

        if (name.contains("/")) {
            throw new SyntaxError(
                "name '" + name + "' cannot contain '/'",
                pos
            );
        }
    }

    private void bind(
        Map<String, CanonicalName> names,
        CanonicalName canonical,
        TokenPos pos
    ) {
        var existing = names.putIfAbsent(canonical.name(), canonical);

        if (existing != null) {
            throw new SyntaxError(
                "'" + canonical + "' conflicts with '" + existing + "'",
                pos
            );
        }
    }

    private List<Resolved.Declaration> resolveModule(Ast.Module module) {
        var imported = new HashSet<String>();
        var names = new HashMap<String, CanonicalName>();

        imported.add(module.name());

        for (var decl : module.declarations()) {
            bind(
                names,
                new CanonicalName(module.name(), decl.name()),
                decl.pos()
            );
        }

        for (var imp : module.imports()) {
            if (!imported.add(imp.module())) {
                throw new SyntaxError(
                    "duplicate import of '" + imp.module() + "'",
                    imp.pos()
                );
            }

            if (imp.open()) {
                for (var decl : modules.get(imp.module()).declarations()) {
                    bind(
                        names,
                        new CanonicalName(imp.module(), decl.name()),
                        imp.pos()
                    );
                }
            }
        }

        var resolved = new ArrayList<Resolved.Declaration>();

        for (var decl : module.declarations()) {
            var params = new HashSet<String>();

            for (var param : decl.params()) {
                checkName(param, decl.pos());

                if (names.containsKey(param)) {
                    throw new SyntaxError(
                        "type parameter '" +
                            param +
                            "' conflicts with '" +
                            names.get(param) +
                            "'",
                        decl.pos()
                    );
                }

                if (!params.add(param)) {
                    throw new SyntaxError(
                        "duplicate type parameter '" + param + "'",
                        decl.pos()
                    );
                }
            }

            var self = new CanonicalName(module.name(), decl.name());
            var scope = new Scope(self, imported, names, params);
            resolved.add(resolveDeclaration(decl, scope));
        }

        return resolved;
    }

    private Resolved.Declaration resolveDeclaration(
        Ast.Declaration decl,
        Scope scope
    ) {
        return switch (decl) {
            case Ast.Alias a -> new Resolved.Alias(
                scope.self(),
                a.params(),
                resolveType(a.target(), scope),
                a.pos()
            );
            case Ast.Native n -> new Resolved.Native(
                scope.self(),
                n.params(),
                n.kind(),
                resolveType(n.size(), scope),
                n.pos()
            );
            case Ast.Struct s -> new Resolved.Struct(
                scope.self(),
                s.params(),
                s
                    .fields()
                    .stream()
                    .map(f ->
                        new Resolved.Field(
                            f.name(),
                            resolveType(f.type(), scope),
                            f.pos()
                        )
                    )
                    .toList(),
                s.pos()
            );
            // Every module implicitly imports the prelude, which has to define u8. The tag is
            // written qualified, so a local declaration named u8 cannot shadow it.
            case Ast.Union u -> new Resolved.Union(
                scope.self(),
                u.params(),
                u
                    .variants()
                    .stream()
                    .map(v ->
                        new Resolved.Variant(
                            v.name(),
                            resolveType(v.type(), scope),
                            v.pos()
                        )
                    )
                    .toList(),
                resolveRef(
                    new Ast.Ref(
                        ModuleLoader.PRELUDE + "/u8",
                        List.of(),
                        u.pos()
                    ),
                    scope
                ),
                u.pos()
            );
        };
    }

    private Resolved.Type resolveType(Ast.Type type, Scope scope) {
        return switch (type) {
            case Ast.Ref r -> resolveRef(r, scope);
            case Ast.Array a -> new Resolved.Array(
                resolveType(a.element(), scope),
                resolveType(a.size(), scope),
                a.pos()
            );
            case Ast.Slice s -> new Resolved.Slice(
                resolveType(s.element(), scope),
                resolveType(s.size(), scope),
                s.pos()
            );
            case Ast.Bytes b -> new Resolved.Bytes(
                resolveType(b.size(), scope),
                b.pos()
            );
            case Ast.Bits b -> new Resolved.Bits(
                resolveType(b.size(), scope),
                b.pos()
            );
            case Ast.Number n -> new Resolved.Number(n.value(), n.pos());
        };
    }

    private Resolved.Type resolveRef(Ast.Ref ref, Scope scope) {
        var name = ref.name();
        CanonicalName canonical;

        if (scope.params().contains(name)) {
            if (!ref.args().isEmpty()) {
                throw new SyntaxError(
                    "type parameter '" + name + "' cannot take arguments",
                    ref.pos()
                );
            }

            return new Resolved.Param(name, ref.pos());
        } else if (name.contains("/")) {
            var slash = name.indexOf('/');
            canonical = new CanonicalName(
                name.substring(0, slash),
                name.substring(slash + 1)
            );

            if (!scope.imported().contains(canonical.module())) {
                throw new SyntaxError(
                    "module '" + canonical.module() + "' is not imported",
                    ref.pos()
                );
            }

            if (!declarations.containsKey(canonical)) {
                throw new SyntaxError("unknown type '" + name + "'", ref.pos());
            }
        } else {
            canonical = scope.names().get(name);

            if (canonical == null) {
                throw new SyntaxError("unknown type '" + name + "'", ref.pos());
            }
        }

        var decl = declarations.get(canonical);

        if (decl.params().size() != ref.args().size()) {
            throw new SyntaxError(
                "'" +
                    canonical +
                    "' expects " +
                    decl.params().size() +
                    " argument(s), got " +
                    ref.args().size(),
                ref.pos()
            );
        }

        var args = ref
            .args()
            .stream()
            .map(arg -> resolveType(arg, scope))
            .toList();

        return new Resolved.Ref(canonical, args, ref.pos());
    }
}

// >-------------------------------------------------------------- Kind Checking

final class KindChecker {

    private static final int TYPE = 0,
        NUMBER = 1;

    private final Map<CanonicalName, Integer> bases = new HashMap<>();
    private int[] parent;

    void check(Resolved.Program program) {
        int next = 2;

        for (var decl : program.declarations().values()) {
            bases.put(decl.name(), next);
            next += decl.params().size();
        }

        parent = new int[next];

        for (int i = 0; i < next; i++) {
            parent[i] = i;
        }

        for (var decl : program.declarations().values()) {
            try {
                checkDeclaration(decl);
            } catch (SyntaxError e) {
                throw e.inFile(
                    program.modules().get(decl.name().module()).file()
                );
            }
        }
    }

    private void checkDeclaration(Resolved.Declaration decl) {
        var params = new HashMap<String, Integer>();
        int base = bases.get(decl.name());

        for (int i = 0; i < decl.params().size(); i++) {
            params.put(decl.params().get(i), base + i);
        }

        switch (decl) {
            case Resolved.Alias a -> expect(a.target(), TYPE, params);
            case Resolved.Native n -> expect(n.size(), NUMBER, params);
            case Resolved.Struct s -> {
                for (var field : s.fields()) {
                    expect(field.type(), TYPE, params);
                }
            }
            case Resolved.Union u -> {
                for (var variant : u.variants()) {
                    expect(variant.type(), TYPE, params);
                }

                expect(u.tag(), TYPE, params);
            }
        }
    }

    private void expect(
        Resolved.Type type,
        int expected,
        Map<String, Integer> params
    ) {
        switch (type) {
            case Resolved.Param p -> unify(expected, params.get(p.name()), p);
            case Resolved.Number n -> unify(expected, NUMBER, n);
            case Resolved.Ref r -> {
                unify(expected, TYPE, r);
                int base = bases.get(r.name());

                for (int i = 0; i < r.args().size(); i++) {
                    expect(r.args().get(i), base + i, params);
                }
            }
            case Resolved.Bytes b -> {
                unify(expected, TYPE, b);
                expect(b.size(), NUMBER, params);
            }
            case Resolved.Bits b -> {
                unify(expected, TYPE, b);
                expect(b.size(), NUMBER, params);
            }
            case Resolved.Array a -> {
                unify(expected, TYPE, a);
                expect(a.element(), TYPE, params);
                expect(a.size(), NUMBER, params);
            }
            case Resolved.Slice s -> {
                unify(expected, TYPE, s);
                expect(s.element(), TYPE, params);
                expect(s.size(), TYPE, params);
            }
        }
    }

    private int find(int node) {
        while (parent[node] != node) {
            parent[node] = parent[parent[node]];
            node = parent[node];
        }

        return node;
    }

    private void unify(int expected, int actual, Resolved.Type at) {
        int a = find(expected);
        int b = find(actual);

        if (a == b) {
            return;
        }

        if (a <= NUMBER && b <= NUMBER) {
            var got =
                at instanceof Resolved.Param p
                    ? "type parameter '" +
                      p.name() +
                      "', which is " +
                      describe(b)
                    : describe(b);

            throw new SyntaxError(
                "expected " + describe(a) + ", got " + got,
                at.pos()
            );
        }

        if (a <= NUMBER) {
            parent[b] = a;
        } else {
            parent[a] = b;
        }
    }

    private static String describe(int kind) {
        return kind == TYPE ? "a type" : "a number";
    }
}

// >--------------------------------------------------------- Monomorphization

String monoToString(Mono.Arg arg) {
    return switch (arg) {
        case Mono.Number n -> Integer.toString(n.value());
        case Mono.Ref r -> instanceToString(r.instance());
        case Mono.Bytes b -> "(bytes " + b.size() + ")";
        case Mono.Bits b -> "(bits " + b.size() + ")";
        case Mono.Array a -> "(array " +
            monoToString(a.element()) +
            " " +
            a.length() +
            ")";
        case Mono.Slice s -> "(slice " +
            monoToString(s.element()) +
            " " +
            monoToString(s.length()) +
            ")";
    };
}

String instanceToString(Mono.Instance instance) {
    if (instance.args().isEmpty()) {
        return instance.name().toString();
    }

    return instance
        .args()
        .stream()
        .map(arg -> monoToString(arg))
        .collect(Collectors.joining(" ", "(" + instance.name() + " ", ")"));
}

final class Monomorphizer {

    static final int MAX_SIZE = 256;

    private final Resolved.Program program;
    private final SequencedMap<Mono.Instance, Mono.Declaration> done =
        new LinkedHashMap<>();
    private final List<Mono.Instance> stack = new ArrayList<>();

    Monomorphizer(Resolved.Program program) {
        this.program = program;
    }

    Mono.Program monomorphize() {
        for (var decl : program.declarations().values()) {
            if (decl.params().isEmpty()) {
                instantiate(
                    new Mono.Instance(decl.name(), List.of()),
                    decl.pos()
                );
            }
        }

        return new Mono.Program(done);
    }

    private void instantiate(Mono.Instance instance, TokenPos at) {
        if (
            instance
                .args()
                .stream()
                .mapToInt(arg -> size(arg))
                .sum() > MAX_SIZE
        ) {
            throw new SyntaxError(
                "arguments of '" +
                    instance.name() +
                    "' are too large; does it use itself with growing arguments?",
                at
            );
        }

        if (done.containsKey(instance) || stack.contains(instance)) {
            return;
        }

        var decl = program.declarations().get(instance.name());
        var env = new HashMap<String, Mono.Arg>();

        for (int i = 0; i < decl.params().size(); i++) {
            env.put(decl.params().get(i), instance.args().get(i));
        }

        stack.add(instance);

        try {
            done.put(instance, instantiateDeclaration(instance, decl, env));
        } catch (SyntaxError e) {
            throw e.inFile(
                program.modules().get(instance.name().module()).file()
            );
        } finally {
            stack.removeLast();
        }
    }

    private static int size(Mono.Arg arg) {
        return switch (arg) {
            case Mono.Number _ -> 1;
            case Mono.Bytes _ -> 1;
            case Mono.Bits _ -> 1;
            case Mono.Array a -> 1 + size(a.element());
            case Mono.Slice s -> 1 + size(s.element()) + size(s.length());
            case Mono.Ref r -> 1 +
                r
                    .instance()
                    .args()
                    .stream()
                    .mapToInt(a -> size(a))
                    .sum();
        };
    }

    private Mono.Declaration instantiateDeclaration(
        Mono.Instance instance,
        Resolved.Declaration decl,
        Map<String, Mono.Arg> env
    ) {
        return switch (decl) {
            case Resolved.Alias a -> new Mono.Alias(
                instance,
                monoType(a.target(), env)
            );
            case Resolved.Native n -> new Mono.Native(
                instance,
                n.kind(),
                monoNumber(n.size(), env)
            );
            case Resolved.Struct s -> new Mono.Struct(
                instance,
                s
                    .fields()
                    .stream()
                    .map(f -> new Mono.Field(f.name(), monoType(f.type(), env)))
                    .toList()
            );
            case Resolved.Union u -> new Mono.Union(
                instance,
                u
                    .variants()
                    .stream()
                    .map(v ->
                        new Mono.Variant(v.name(), monoType(v.type(), env))
                    )
                    .toList(),
                monoType(u.tag(), env)
            );
        };
    }

    private Mono.Arg monoArg(Resolved.Type type, Map<String, Mono.Arg> env) {
        return switch (type) {
            case Resolved.Number n -> new Mono.Number(n.value());
            case Resolved.Param p -> env.get(p.name());
            default -> monoType(type, env);
        };
    }

    private Mono.Type monoType(Resolved.Type type, Map<String, Mono.Arg> env) {
        return switch (type) {
            case Resolved.Ref r -> {
                var instance = new Mono.Instance(
                    r.name(),
                    r
                        .args()
                        .stream()
                        .map(arg -> monoArg(arg, env))
                        .toList()
                );
                instantiate(instance, r.pos());
                yield new Mono.Ref(instance);
            }
            case Resolved.Bytes b -> new Mono.Bytes(monoNumber(b.size(), env));
            case Resolved.Bits b -> new Mono.Bits(monoNumber(b.size(), env));
            case Resolved.Array a -> new Mono.Array(
                monoType(a.element(), env),
                monoNumber(a.size(), env)
            );
            case Resolved.Slice s -> new Mono.Slice(
                monoType(s.element(), env),
                monoType(s.size(), env)
            );
            case Resolved.Param p -> {
                if (!(env.get(p.name()) instanceof Mono.Type t)) {
                    throw new IllegalStateException(
                        "number parameter '" + p.name() + "' used as a type"
                    );
                }

                yield t;
            }
            case Resolved.Number n -> throw new IllegalStateException(
                "number " + n.value() + " used as a type"
            );
        };
    }

    private int monoNumber(Resolved.Type type, Map<String, Mono.Arg> env) {
        if (!(monoArg(type, env) instanceof Mono.Number n)) {
            throw new IllegalStateException("type used as a number");
        }

        return n.value();
    }
}

// >---------------------------------------------------------- Layout Generation

final class LayoutError extends RuntimeException {

    LayoutError(String message) {
        super(message);
    }
}

String layoutToString(Layout.Program layout) {
    return layout
        .sizes()
        .entrySet()
        .stream()
        .map(e -> instanceToString(e.getKey()) + " " + e.getValue())
        .collect(Collectors.joining("\n"));
}

final class LayoutCalculator {

    // The minimum size of a type with no finite value, e.g. a struct that contains itself.
    private static final long INFINITE = Long.MAX_VALUE;

    private final Mono.Program program;
    private final Map<Mono.Instance, Long> mins = new HashMap<>();
    private final Map<Mono.Instance, Boolean> fixed = new HashMap<>();

    LayoutCalculator(Mono.Program program) {
        this.program = program;
    }

    Layout.Program calculate() {
        var decls = program.declarations().values();

        for (var decl : decls) {
            if (decl instanceof Mono.Union u && u.variants().isEmpty()) {
                throw error(u, "has no variants");
            }
        }

        // Types can be recursive, so sizes are fixpoints. The minimum sizes start at infinite and
        // shrink until they settle; whatever stays infinite has no finite value.
        for (var decl : decls) {
            mins.put(decl.instance(), INFINITE);
        }

        for (boolean changed = true; changed; ) {
            changed = false;

            for (var decl : decls) {
                long min;

                try {
                    min = min(decl);
                } catch (ArithmeticException e) {
                    throw error(decl, "is too large to lay out");
                }

                if (min < mins.get(decl.instance())) {
                    mins.put(decl.instance(), min);
                    changed = true;
                }
            }
        }

        for (var decl : decls) {
            if (mins.get(decl.instance()) == INFINITE) {
                throw error(
                    decl,
                    "contains itself with nothing to end it, so no value of it is finite"
                );
            }
        }

        // Every type starts out fixed and stops being fixed once a part of it is not.
        for (var decl : decls) {
            fixed.put(decl.instance(), true);
        }

        for (boolean changed = true; changed; ) {
            changed = false;

            for (var decl : decls) {
                if (fixed.get(decl.instance()) && !fixed(decl)) {
                    fixed.put(decl.instance(), false);
                    changed = true;
                }
            }
        }

        for (var decl : decls) {
            check(decl);
        }

        var sizes = new LinkedHashMap<Mono.Instance, Layout.Size>();

        for (var decl : decls) {
            var instance = decl.instance();
            sizes.put(
                instance,
                new Layout.Size(mins.get(instance), fixed.get(instance))
            );
        }

        return new Layout.Program(sizes);
    }

    private long min(Mono.Declaration decl) {
        return switch (decl) {
            case Mono.Alias a -> min(a.target());
            case Mono.Native n -> n.size();
            case Mono.Struct s -> s.fields()
                .stream()
                .mapToLong(f -> min(f.type()))
                .reduce(0, LayoutCalculator::add);
            case Mono.Union u -> add(
                min(u.tag()),
                u
                    .variants()
                    .stream()
                    .mapToLong(v -> min(v.type()))
                    .min()
                    .orElseThrow()
            );
        };
    }

    private long min(Mono.Type type) {
        return switch (type) {
            case Mono.Ref r -> mins.get(r.instance());
            case Mono.Bytes b -> b.size();
            case Mono.Bits b -> bytes(b);
            case Mono.Array a -> a.length() == 0
                ? 0
                : multiply(min(a.element()), a.length());
            // An empty slice is just its length.
            case Mono.Slice s -> min(s.length());
        };
    }

    private boolean fixed(Mono.Declaration decl) {
        return switch (decl) {
            case Mono.Alias a -> fixed(a.target());
            case Mono.Native _ -> true;
            case Mono.Struct s -> s.fields()
                .stream()
                .allMatch(f -> fixed(f.type()));
            case Mono.Union u -> fixed(u.tag()) &&
                u
                    .variants()
                    .stream()
                    .allMatch(v -> fixed(v.type())) &&
                u
                    .variants()
                    .stream()
                    .mapToLong(v -> min(v.type()))
                    .distinct()
                    .count() == 1;
        };
    }

    private boolean fixed(Mono.Type type) {
        return switch (type) {
            case Mono.Ref r -> fixed.get(r.instance());
            case Mono.Bytes _ -> true;
            case Mono.Bits _ -> true;
            case Mono.Array a -> a.length() == 0 || fixed(a.element());
            case Mono.Slice _ -> false;
        };
    }

    private void check(Mono.Declaration decl) {
        switch (decl) {
            case Mono.Alias a -> check(decl, a.target());
            case Mono.Native _ -> {
            }
            case Mono.Struct s -> {
                for (var field : s.fields()) {
                    check(decl, field.type());
                }
            }
            case Mono.Union u -> {
                var tag = unsigned(u.tag());

                if (tag == null) {
                    throw error(
                        u,
                        "has a tag that is not an unsigned integer: " +
                            monoToString(u.tag())
                    );
                }

                if (
                    tag.size() < 8 &&
                    u.variants().size() > 1L << (8 * tag.size())
                ) {
                    throw error(
                        u,
                        "has " +
                            u.variants().size() +
                            " variants, more than its tag " +
                            monoToString(u.tag()) +
                            " can count"
                    );
                }

                for (var variant : u.variants()) {
                    check(decl, variant.type());
                }
            }
        }
    }

    private void check(Mono.Declaration owner, Mono.Type type) {
        switch (type) {
            case Mono.Array a -> check(owner, a.element());
            case Mono.Slice s -> {
                if (unsigned(s.length()) == null) {
                    throw error(
                        owner,
                        "has a slice whose length is not an unsigned integer: " +
                            monoToString(s.length())
                    );
                }

                check(owner, s.element());
            }
            case Mono.Ref _ -> {
            }
            case Mono.Bytes _ -> {
            }
            case Mono.Bits _ -> {
            }
        }
    }

    // The unsigned native a type stands for, through any aliases, or null if it is not one.
    private Mono.Native unsigned(Mono.Type type) {
        while (
            type instanceof Mono.Ref r &&
            program.declarations().get(r.instance()) instanceof Mono.Alias a
        ) {
            type = a.target();
        }

        return type instanceof Mono.Ref r &&
            program.declarations().get(r.instance()) instanceof Mono.Native n &&
            n.kind().equals("unsigned")
            ? n
            : null;
    }

    private static long bytes(Mono.Bits bits) {
        return (bits.size() + 7L) / 8;
    }

    // Infinite stays infinite, and a finite size that overflows throws.
    private static long add(long a, long b) {
        return a == INFINITE || b == INFINITE ? INFINITE : Math.addExact(a, b);
    }

    private static long multiply(long a, long n) {
        return a == INFINITE ? INFINITE : Math.multiplyExact(a, n);
    }

    private LayoutError error(Mono.Declaration decl, String message) {
        return new LayoutError(
            "'" + instanceToString(decl.instance()) + "' " + message
        );
    }
}

// >------------------------------------------------------------ Code Generation

final class CodegenError extends RuntimeException {

    CodegenError(String message) {
        super(message);
    }
}

abstract class CodeWriter<W extends CodeWriter<W>> {

    private final StringBuilder out = new StringBuilder();
    private final String ident_unit;
    private int ident_level = 0;

    CodeWriter(String ident_unit) {
        this.ident_unit = ident_unit;
    }

    @SuppressWarnings("unchecked")
    private W self() {
        return (W) this;
    }

    String code() {
        return out.toString();
    }

    W ident() {
        ident_level++;
        return self();
    }

    W unident() {
        if (ident_level == 0) {
            throw new IllegalStateException("unident() called too many times");
        }

        ident_level--;
        return self();
    }

    W line(String text) {
        if (!text.isEmpty()) {
            for (int i = 0; i < ident_level; i++) {
                out.append(ident_unit);
            }

            out.append(text);
        }

        out.append("\n");
        return self();
    }

    W codeline(String text) {
        return line(text + ";");
    }

    W newline() {
        out.append("\n");
        return self();
    }

    W beginBlock(String header) {
        return line(header + " {").ident();
    }

    W endBlock(String closing) {
        return unident().line(closing);
    }

    W comment(String text) {
        if (text.contains("\n")) {
            return commentBlock(text);
        }

        return line("// " + text);
    }

    W commentBlock(String text) {
        line("/*");
        for (var line : text.split("\n")) {
            line(" * " + line);
        }
        return line(" */");
    }
}

final class NameMangler {

    private final Set<String> keywords;
    private final String language;

    NameMangler(Set<String> keywords, String language) {
        this.keywords = keywords;
        this.language = language;
    }

    String identifier(String name) {
        var id = name.replaceAll("[^A-Za-z0-9_]", "_");
        return keywords.contains(id) ? id + "_" : id;
    }

    // Splits a schema name like `chat-message` or `chatMessage` into its words, which each
    // language joins in its own style.
    static List<String> words(String name) {
        return Arrays.stream(name.split("[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])"))
            .filter(w -> !w.isEmpty())
            .toList();
    }

    // The words of an instance name, mangled from its arguments, e.g. `pair u16 text`.
    static List<String> words(Mono.Instance instance) {
        var out = new ArrayList<>(words(instance.name().name()));

        for (var arg : instance.args()) {
            argWords(arg, out);
        }

        return out;
    }

    private static void argWords(Mono.Arg arg, List<String> out) {
        switch (arg) {
            case Mono.Number n -> out.add(Integer.toString(n.value()));
            case Mono.Ref r -> out.addAll(words(r.instance()));
            case Mono.Bytes b -> out.addAll(
                List.of("bytes", Integer.toString(b.size()))
            );
            case Mono.Bits b -> out.addAll(
                List.of("bits", Integer.toString(b.size()))
            );
            case Mono.Array a -> {
                out.add("array");
                argWords(a.element(), out);
                out.add(Integer.toString(a.length()));
            }
            case Mono.Slice s -> {
                out.add("slice");
                argWords(s.element(), out);
            }
        }
    }

    List<String> memberNames(
        Mono.Instance owner,
        List<String> members,
        Set<String> reserved
    ) {
        var out = new ArrayList<String>();

        for (var member : members) {
            var id = identifier(member);

            while (reserved.contains(id)) {
                id = id + "_";
            }

            if (out.contains(id)) {
                throw new CodegenError(
                    "two members of '" +
                        instanceToString(owner) +
                        "' both become " +
                        language +
                        " name " +
                        id
                );
            }

            out.add(id);
        }

        return out;
    }
}

CodegenError noNativeType(Mono.Native type, String language) {
    return new CodegenError(
        "no " +
            language +
            " type for (#native " +
            type.kind() +
            ") of " +
            type.size() +
            " byte(s) in '" +
            instanceToString(type.instance()) +
            "'"
    );
}

// >-------------------------------------------------------- C++ Code Generation

final class CppCodeWriter extends CodeWriter<CppCodeWriter> {

    CppCodeWriter(String ident_unit) {
        super(ident_unit);
    }

    CppCodeWriter include(String name) {
        return line("#include <" + name + ">");
    }

    CppCodeWriter forwardStruct(String name) {
        return codeline("struct " + name);
    }

    CppCodeWriter beginStruct(String name) {
        return beginBlock("struct " + name);
    }

    CppCodeWriter endStruct() {
        return endBlock("};");
    }

    CppCodeWriter structField(String type, String name) {
        return codeline(type + " " + name);
    }

    CppCodeWriter beginClass(String name) {
        return beginBlock("class " + name);
    }

    CppCodeWriter endClass() {
        return endBlock("};");
    }

    CppCodeWriter classField(String type, String name) {
        return codeline(type + " " + name);
    }

    CppCodeWriter beginFunction(
        String returnType,
        String name,
        List<String> params
    ) {
        return beginBlock(
            returnType + " " + name + "(" + String.join(", ", params) + ")"
        );
    }

    CppCodeWriter endFunction() {
        return endBlock("}");
    }

    CppCodeWriter beginEnumClass(String name, String type) {
        return beginBlock("enum class " + name + " : " + type);
    }

    CppCodeWriter endEnumClass() {
        return endBlock("};");
    }

    CppCodeWriter enumClassVariant(String name, String value) {
        return line(name + " = " + value + ",");
    }

    CppCodeWriter alias(String name, String target) {
        return codeline("using " + name + " = " + target);
    }

    CppCodeWriter beginNamespace(String name) {
        return beginBlock("namespace " + name);
    }

    CppCodeWriter endNamespace() {
        return endBlock("}");
    }
}

final class CppCodeGenerator {

    static final Set<String> keywords = Set.of(
        "alignas",
        "alignof",
        "and",
        "and_eq",
        "asm",
        "auto",
        "bitand",
        "bitor",
        "bool",
        "break",
        "case",
        "catch",
        "char",
        "char8_t",
        "char16_t",
        "char32_t",
        "class",
        "co_await",
        "co_return",
        "co_yield",
        "compl",
        "concept",
        "const",
        "const_cast",
        "consteval",
        "constexpr",
        "constinit",
        "continue",
        "decltype",
        "default",
        "delete",
        "do",
        "double",
        "dynamic_cast",
        "else",
        "enum",
        "explicit",
        "export",
        "extern",
        "false",
        "float",
        "for",
        "friend",
        "goto",
        "if",
        "inline",
        "int",
        "long",
        "mutable",
        "namespace",
        "new",
        "noexcept",
        "not",
        "not_eq",
        "nullptr",
        "operator",
        "or",
        "or_eq",
        "private",
        "protected",
        "public",
        "register",
        "reinterpret_cast",
        "requires",
        "return",
        "short",
        "signed",
        "sizeof",
        "static",
        "static_assert",
        "static_cast",
        "struct",
        "switch",
        "template",
        "this",
        "thread_local",
        "throw",
        "true",
        "try",
        "typedef",
        "typeid",
        "typename",
        "union",
        "unsigned",
        "using",
        "virtual",
        "void",
        "volatile",
        "wchar_t",
        "while",
        "xor",
        "xor_eq"
    );

    private final CppCodeWriter writer;
    private final String namespace;
    // Names the runtime declares in the top namespace, which a module namespace must not take.
    static final Set<String> runtimeNames = Set.of(
        "std",
        "error",
        "writer",
        "reader"
    );

    // Every struct and union gets these members, so no field or variant may take them.
    static final Set<String> codecMembers = Set.of("to_bytes", "from_bytes");

    private final NameMangler mangler = new NameMangler(keywords, "C++");
    private Map<Mono.Instance, Mono.Declaration> declarations;
    private Layout.Program layout;
    private final Map<Mono.Instance, String> names = new HashMap<>();
    private String currentNamespace = null;

    private boolean namespaceStart = true;
    private boolean afterStruct = false;

    CppCodeGenerator(String namespace, String ident) {
        this.namespace = namespace;
        this.writer = new CppCodeWriter(ident);
    }

    Map<String, String> generate(
        Mono.Program program,
        Layout.Program layout,
        String header
    ) {
        declarations = program.declarations();
        this.layout = layout;

        assignNames(program);
        var ordered = order(program);

        writer.line("#pragma once").newline();
        writer.comment("Generated by bajtek. Do not edit.").newline();
        includes();
        writer.newline();
        runtime();
        writer.newline();

        for (var decl : ordered) {
            if (decl instanceof Mono.Struct || decl instanceof Mono.Union) {
                enterNamespace(decl.instance());
                writer.forwardStruct(names.get(decl.instance()));
            }
        }

        for (var decl : ordered) {
            enterNamespace(decl.instance());

            switch (decl) {
                case Mono.Alias a -> emitAlias(a);
                case Mono.Native n -> emitNative(n);
                case Mono.Struct s -> emitStruct(s);
                case Mono.Union u -> emitUnion(u);
            }
        }

        // Every codec is declared before any is defined, so recursive types can call each other.
        for (var decl : ordered) {
            enterNamespace(decl.instance());
            separate(false);
            writer.codeline(signature("encode", decl));
            writer.codeline(signature("decode", decl));
        }

        for (var decl : ordered) {
            enterNamespace(decl.instance());
            emitCodec(decl);
        }

        if (currentNamespace != null) {
            writer.endNamespace();
        }

        return Map.of(header + ".hpp", writer.code());
    }

    private void includes() {
        writer
            .include("algorithm")
            .include("array")
            .include("bit")
            .include("bitset")
            .include("cstddef")
            .include("cstdint")
            .include("expected")
            .include("span")
            .include("utility")
            .include("variant")
            .include("vector");
    }

    // The error codes, and the writer and reader every codec works on. Values are little-endian.
    // Every header carries the runtime, so it is guarded for headers included together.
    private void runtime() {
        var guard =
            "BAJTEK_RUNTIME_" + namespace.toUpperCase().replace("::", "_");
        var code = """
        #ifndef %s
        #define %s

        namespace %s {
            enum class error : std::uint8_t {
                unexpected_end, // the input ends in the middle of a value
                trailing_bytes, // the input goes on after the value
                invalid_bool,   // a bool that is neither 0 nor 1
                invalid_tag,    // a union tag with no variant, or a union holding no value
                invalid_bits,   // a (bits N) with bits set past N
                too_long,       // a slice with more elements than its length can count
            };

            struct writer {
                std::vector<std::byte> bytes;

                void write(std::uint64_t value, std::size_t size) {
                    for (std::size_t i = 0; i < size; i++) {
                        bytes.push_back(static_cast<std::byte>(value >> (8 * i)));
                    }
                }

                void write_bytes(const std::byte* data, std::size_t size) {
                    bytes.insert(bytes.end(), data, data + size);
                }
            };

            struct reader {
                std::span<const std::byte> bytes;

                std::expected<std::uint64_t, error> read(std::size_t size) {
                    if (bytes.size() < size) {
                        return std::unexpected(error::unexpected_end);
                    }

                    std::uint64_t value = 0;

                    for (std::size_t i = 0; i < size; i++) {
                        value |= std::to_integer<std::uint64_t>(bytes[i]) << (8 * i);
                    }

                    bytes = bytes.subspan(size);
                    return value;
                }

                std::expected<void, error> read_bytes(std::byte* data, std::size_t size) {
                    if (bytes.size() < size) {
                        return std::unexpected(error::unexpected_end);
                    }

                    std::copy_n(bytes.begin(), size, data);
                    bytes = bytes.subspan(size);
                    return {};
                }
            };
        }

        #endif""".formatted(guard, guard, namespace);

        for (var line : code.split("\n")) {
            writer.line(line);
        }
    }

    private String namespaceOf(Mono.Instance instance) {
        var module = mangler.identifier(
            snake(NameMangler.words(instance.name().module()))
        );
        return (
            namespace +
            "::" +
            (runtimeNames.contains(module) ? module + "_" : module)
        );
    }

    private void assignNames(Mono.Program program) {
        var taken = new HashMap<String, Mono.Instance>();
        var modules = new HashMap<String, String>();

        for (var decl : program.declarations().values()) {
            var instance = decl.instance();
            var ns = namespaceOf(instance);
            var module = modules.putIfAbsent(ns, instance.name().module());

            if (module != null && !module.equals(instance.name().module())) {
                throw new CodegenError(
                    "modules '" +
                        module +
                        "' and '" +
                        instance.name().module() +
                        "' both become C++ namespace " +
                        ns
                );
            }

            var name = mangler.identifier(snake(NameMangler.words(instance)));
            var qualified = ns + "::" + name;
            var other = taken.putIfAbsent(qualified, instance);

            if (other != null) {
                throw new CodegenError(
                    "'" +
                        instanceToString(other) +
                        "' and '" +
                        instanceToString(instance) +
                        "' both become C++ type " +
                        qualified
                );
            }

            names.put(instance, name);
        }

        // Codecs live next to their types, so they must not take a type's name.
        for (var instance : names.keySet()) {
            for (var verb : List.of("encode", "decode")) {
                var function =
                    namespaceOf(instance) +
                    "::" +
                    verb +
                    "_" +
                    names.get(instance);
                var other = taken.get(function);

                if (other != null) {
                    throw new CodegenError(
                        "the C++ function " +
                            function +
                            " for '" +
                            instanceToString(instance) +
                            "' has the name of the C++ type for '" +
                            instanceToString(other) +
                            "'"
                    );
                }
            }
        }
    }

    // C++ needs a full definition of every type stored by value, and every alias (natives
    // included) before it is used. Structs and unions are forward declared, which is enough for std::vector elements.
    private List<Mono.Declaration> order(Mono.Program program) {
        var done = new LinkedHashSet<Mono.Instance>();
        var visiting = new HashSet<Mono.Instance>();

        for (var decl : program.declarations().values()) {
            visit(decl.instance(), visiting, done);
        }

        return done.stream().map(declarations::get).toList();
    }

    private void visit(
        Mono.Instance instance,
        Set<Mono.Instance> visiting,
        Set<Mono.Instance> done
    ) {
        if (done.contains(instance)) {
            return;
        }

        if (!visiting.add(instance)) {
            throw new CodegenError(
                "'" +
                    instanceToString(instance) +
                    "' contains itself by value or through an alias, which C++ cannot" +
                    " express"
            );
        }

        for (var dependency : dependencies(declarations.get(instance))) {
            visit(dependency, visiting, done);
        }

        visiting.remove(instance);
        done.add(instance);
    }

    private Set<Mono.Instance> dependencies(Mono.Declaration decl) {
        var out = new LinkedHashSet<Mono.Instance>();

        switch (decl) {
            case Mono.Alias a -> declared(a.target(), out);
            case Mono.Native _ -> {
            }
            case Mono.Struct s -> {
                for (var field : s.fields()) {
                    complete(field.type(), out, new HashSet<>());
                }
            }
            case Mono.Union u -> {
                for (var variant : u.variants()) {
                    complete(variant.type(), out, new HashSet<>());
                }
            }
        }

        return out;
    }

    private void declared(Mono.Type type, Set<Mono.Instance> out) {
        switch (type) {
            case Mono.Ref r -> {
                var decl = declarations.get(r.instance());

                if (decl instanceof Mono.Alias || decl instanceof Mono.Native) {
                    out.add(r.instance());
                }
            }
            case Mono.Array a -> declared(a.element(), out);
            case Mono.Slice s -> declared(s.element(), out);
            case Mono.Bytes _ -> {
            }
            case Mono.Bits _ -> {
            }
        }
    }

    // A value of the type is stored, so everything it is made of must be defined, including
    // whatever an alias stands for.
    private void complete(
        Mono.Type type,
        Set<Mono.Instance> out,
        Set<Mono.Instance> seen
    ) {
        switch (type) {
            case Mono.Ref r -> {
                out.add(r.instance());

                if (
                    declarations.get(r.instance()) instanceof Mono.Alias a &&
                    seen.add(r.instance())
                ) {
                    complete(a.target(), out, seen);
                }
            }
            case Mono.Array a -> complete(a.element(), out, seen);
            case Mono.Slice s -> declared(s.element(), out);
            case Mono.Bytes _ -> {
            }
            case Mono.Bits _ -> {
            }
        }
    }

    private void enterNamespace(Mono.Instance instance) {
        var ns = namespaceOf(instance);

        if (ns.equals(currentNamespace)) {
            return;
        }

        if (currentNamespace != null) {
            writer.endNamespace().newline();
        }

        writer.beginNamespace(ns);
        currentNamespace = ns;
        namespaceStart = true;
        afterStruct = false;
    }

    private void separate(boolean struct) {
        if (!namespaceStart && (struct || afterStruct)) {
            writer.newline();
        }

        namespaceStart = false;
        afterStruct = struct;
    }

    private String type(Mono.Type type) {
        return switch (type) {
            case Mono.Ref r -> "::" +
                namespaceOf(r.instance()) +
                "::" +
                names.get(r.instance());
            case Mono.Bytes b -> "std::array<std::byte, " + b.size() + ">";
            case Mono.Bits b -> bits(b.size());
            case Mono.Array a -> "std::array<" +
                type(a.element()) +
                ", " +
                a.length() +
                ">";
            case Mono.Slice s -> "std::vector<" + type(s.element()) + ">";
        };
    }

    // C++ names are snake_case, like the standard library.
    private static String snake(List<String> words) {
        return words
            .stream()
            .map(w -> w.toLowerCase())
            .collect(Collectors.joining("_"));
    }

    private static String bits(int size) {
        if (size <= 8) return "std::uint8_t";
        if (size <= 16) return "std::uint16_t";
        if (size <= 32) return "std::uint32_t";
        if (size <= 64) return "std::uint64_t";
        return "std::bitset<" + size + ">";
    }

    private String nativeType(Mono.Native type) {
        return switch (type.kind() + " " + type.size()) {
            case "unsigned 1" -> "std::uint8_t";
            case "unsigned 2" -> "std::uint16_t";
            case "unsigned 4" -> "std::uint32_t";
            case "unsigned 8" -> "std::uint64_t";
            case "signed 1" -> "std::int8_t";
            case "signed 2" -> "std::int16_t";
            case "signed 4" -> "std::int32_t";
            case "signed 8" -> "std::int64_t";
            case "float 4" -> "float";
            case "float 8" -> "double";
            case "bool 1" -> "bool";
            case "char 1" -> "char";
            default -> throw noNativeType(type, "C++");
        };
    }

    private void emitAlias(Mono.Alias alias) {
        separate(false);
        writer.alias(names.get(alias.instance()), type(alias.target()));
    }

    private void emitNative(Mono.Native type) {
        separate(false);
        writer.alias(names.get(type.instance()), nativeType(type));
    }

    private void emitStruct(Mono.Struct struct) {
        var fields = mangler.memberNames(
            struct.instance(),
            struct
                .fields()
                .stream()
                .map(f -> snake(NameMangler.words(f.name())))
                .toList(),
            codecMembers
        );

        separate(true);
        writer.beginStruct(names.get(struct.instance()));

        for (int i = 0; i < fields.size(); i++) {
            writer.structField(
                type(struct.fields().get(i).type()),
                fields.get(i)
            );
        }

        if (!fields.isEmpty()) {
            writer.newline();
        }

        codecMembers(struct.instance());
        writer.endStruct();
    }

    private void codecMembers(Mono.Instance instance) {
        writer
            .codeline(
                "std::expected<std::vector<std::byte>, " +
                    runtime("error") +
                    "> to_bytes() const"
            )
            .codeline(
                "static std::expected<" +
                    names.get(instance) +
                    ", " +
                    runtime("error") +
                    "> from_bytes(std::span<const std::byte> bytes)"
            );
    }

    // Each variant is a wrapper struct, so variants keep their names and two variants of the
    // same type stay distinct. The variant member is called `value`, so no wrapper may be, and a
    // nested struct cannot have the name of the union holding it either.
    private void emitUnion(Mono.Union union) {
        if (union.variants().isEmpty()) {
            throw new CodegenError(
                "'" + instanceToString(union.instance()) + "' has no variants"
            );
        }

        var name = names.get(union.instance());
        var variants = mangler.memberNames(
            union.instance(),
            union
                .variants()
                .stream()
                .map(v -> snake(NameMangler.words(v.name())))
                .toList(),
            Stream.concat(
                Stream.of("value", name),
                codecMembers.stream()
            ).collect(Collectors.toSet())
        );

        separate(true);
        writer.beginStruct(name);

        for (int i = 0; i < variants.size(); i++) {
            writer.line(
                "struct " +
                    variants.get(i) +
                    " { " +
                    type(union.variants().get(i).type()) +
                    " value; };"
            );
        }

        writer
            .newline()
            .structField(
                "std::variant<" + String.join(", ", variants) + ">",
                "value"
            )
            .newline();

        codecMembers(union.instance());
        writer.endStruct();
    }

    // >--------------------------------------------------------------------- Codecs

    // Codecs are generated from the schema type, not the C++ type: an alias is just a `using`, so
    // two schema types with different encodings, like slices with different length types, can
    // share a C++ type. Every instance gets an encode_ and decode_ function, a reference calls
    // them, and arrays, slices, bytes and bits are written out in place.

    // Locals of the function being generated are numbered, so nested loops do not clash.
    private int locals = 0;

    private String local(String prefix) {
        return prefix + locals++;
    }

    private String runtime(String name) {
        return "::" + namespace + "::" + name;
    }

    private String function(String verb, Mono.Instance instance) {
        return (
            "::" +
            namespaceOf(instance) +
            "::" +
            verb +
            "_" +
            names.get(instance)
        );
    }

    private String fail(String error) {
        return (
            "return std::unexpected(" + runtime("error") + "::" + error + ");"
        );
    }

    private String signature(String verb, Mono.Declaration decl) {
        // A struct with no fields neither writes nor reads anything.
        var unused =
            decl instanceof Mono.Struct s && s.fields().isEmpty()
                ? "[[maybe_unused]] "
                : "";
        var type = type(new Mono.Ref(decl.instance()));
        var params = verb.equals("encode")
            ? unused +
              runtime("writer") +
              "& w, " +
              unused +
              "const " +
              type +
              "& v"
            : unused + runtime("reader") + "& r, " + unused + type + "& v";

        return (
            "inline std::expected<void, " +
            runtime("error") +
            "> " +
            verb +
            "_" +
            names.get(decl.instance()) +
            "(" +
            params +
            ")"
        );
    }

    private void emitCodec(Mono.Declaration decl) {
        separate(true);
        locals = 0;
        writer.beginBlock(signature("encode", decl));

        switch (decl) {
            case Mono.Alias a -> encode(a.target(), "v");
            case Mono.Native n -> encodeNative(n);
            case Mono.Struct s -> {
                var fields = fieldNames(s);

                for (int i = 0; i < fields.size(); i++) {
                    encode(s.fields().get(i).type(), "v." + fields.get(i));
                }
            }
            case Mono.Union u -> encodeUnion(u);
        }

        writer.codeline("return {}").endFunction();

        separate(true);
        locals = 0;
        writer.beginBlock(signature("decode", decl));

        switch (decl) {
            case Mono.Alias a -> decode(a.target(), "v");
            case Mono.Native n -> decodeNative(n);
            case Mono.Struct s -> {
                var fields = fieldNames(s);

                for (int i = 0; i < fields.size(); i++) {
                    decode(s.fields().get(i).type(), "v." + fields.get(i));
                }
            }
            case Mono.Union u -> decodeUnion(u);
        }

        writer.codeline("return {}").endFunction();

        if (decl instanceof Mono.Struct || decl instanceof Mono.Union) {
            emitCodecMembers(decl.instance());
        }
    }

    private List<String> fieldNames(Mono.Struct struct) {
        return mangler.memberNames(
            struct.instance(),
            struct
                .fields()
                .stream()
                .map(f -> snake(NameMangler.words(f.name())))
                .toList(),
            codecMembers
        );
    }

    private void emitCodecMembers(Mono.Instance instance) {
        var name = names.get(instance);
        var error = runtime("error");

        separate(true);
        writer
            .beginBlock(
                "inline std::expected<std::vector<std::byte>, " +
                    error +
                    "> " +
                    name +
                    "::to_bytes() const"
            )
            .codeline(runtime("writer") + " w")
            .codeline(
                "w.bytes.reserve(" + layout.sizes().get(instance).min() + ")"
            )
            .line(
                "if (auto e = " +
                    function("encode", instance) +
                    "(w, *this); !e) return std::unexpected(e.error());"
            )
            .codeline("return std::move(w.bytes)")
            .endFunction();

        separate(true);
        writer
            .beginBlock(
                "inline std::expected<" +
                    name +
                    ", " +
                    error +
                    "> " +
                    name +
                    "::from_bytes(std::span<const std::byte> bytes)"
            )
            .codeline(runtime("reader") + " r{bytes}")
            .codeline(name + " v")
            .line(
                "if (auto e = " +
                    function("decode", instance) +
                    "(r, v); !e) return std::unexpected(e.error());"
            )
            .line("if (!r.bytes.empty()) " + fail("trailing_bytes"))
            .codeline("return v")
            .endFunction();
    }

    // The native type behind a type, through any aliases.
    private Mono.Native nativeOf(Mono.Type type) {
        while (
            type instanceof Mono.Ref r &&
            declarations.get(r.instance()) instanceof Mono.Alias a
        ) {
            type = a.target();
        }

        if (
            type instanceof Mono.Ref r &&
            declarations.get(r.instance()) instanceof Mono.Native n
        ) {
            return n;
        }

        throw new IllegalStateException("not a native: " + monoToString(type));
    }

    private void encodeNative(Mono.Native type) {
        var size = type.size();
        var value = switch (type.kind()) {
            case "unsigned" -> "v";
            case "signed" -> "static_cast<std::uint64_t>(v)";
            case "float" -> "std::bit_cast<std::uint" + 8 * size + "_t>(v)";
            case "bool" -> "v ? 1 : 0";
            case "char" -> "static_cast<unsigned char>(v)";
            default -> throw noNativeType(type, "C++");
        };

        writer.codeline("w.write(" + value + ", " + size + ")");
    }

    private void decodeNative(Mono.Native type) {
        var size = type.size();
        var cpp = nativeType(type);

        writer
            .codeline("auto x = r.read(" + size + ")")
            .line("if (!x) return std::unexpected(x.error());");

        switch (type.kind()) {
            case "unsigned", "signed", "char" -> writer.codeline(
                "v = static_cast<" + cpp + ">(*x)"
            );
            case "float" -> writer.codeline(
                "v = std::bit_cast<" +
                    cpp +
                    ">(static_cast<std::uint" +
                    8 * size +
                    "_t>(*x))"
            );
            case "bool" -> writer
                .line("if (*x > 1) " + fail("invalid_bool"))
                .codeline("v = *x == 1");
            default -> throw noNativeType(type, "C++");
        }
    }

    private void encode(Mono.Type type, String value) {
        switch (type) {
            case Mono.Ref r -> writer.line(
                "if (auto e = " +
                    function("encode", r.instance()) +
                    "(w, " +
                    value +
                    "); !e) return e;"
            );
            case Mono.Bytes b -> writer.codeline(
                "w.write_bytes(" + value + ".data(), " + b.size() + ")"
            );
            case Mono.Bits b -> encodeBits(b.size(), value);
            case Mono.Array a -> {
                var x = local("x");

                writer.beginBlock(
                    "for (const auto& " + x + " : " + value + ")"
                );
                encode(a.element(), x);
                writer.endBlock("}");
            }
            case Mono.Slice s -> {
                var size = nativeOf(s.length()).size();

                if (size < 8) {
                    writer.line(
                        "if (" +
                            value +
                            ".size() > " +
                            ((1L << (8 * size)) - 1) +
                            "ull) " +
                            fail("too_long")
                    );
                }

                encode(
                    s.length(),
                    "static_cast<" +
                        type(s.length()) +
                        ">(" +
                        value +
                        ".size())"
                );

                var x = local("x");

                writer.beginBlock(
                    "for (const auto& " + x + " : " + value + ")"
                );
                encode(s.element(), x);
                writer.endBlock("}");
            }
        }
    }

    // Bits go least significant first, and the bits past N in the last byte are zero.
    private void encodeBits(int size, String value) {
        var bytes = (size + 7) / 8;

        if (size <= 64) {
            if (size % 8 != 0) {
                writer.line(
                    "if (" +
                        value +
                        " >> " +
                        size +
                        " != 0) " +
                        fail("invalid_bits")
                );
            }

            writer.codeline("w.write(" + value + ", " + bytes + ")");
            return;
        }

        var i = local("i");
        var j = local("j");
        var b = local("b");

        writer
            .beginBlock(
                "for (std::size_t " +
                    i +
                    " = 0; " +
                    i +
                    " < " +
                    bytes +
                    "; " +
                    i +
                    "++)"
            )
            .codeline("std::uint64_t " + b + " = 0")
            .beginBlock(
                "for (std::size_t " +
                    j +
                    " = 0; " +
                    j +
                    " < 8 && 8 * " +
                    i +
                    " + " +
                    j +
                    " < " +
                    size +
                    "; " +
                    j +
                    "++)"
            )
            .line(
                "if (" +
                    value +
                    "[8 * " +
                    i +
                    " + " +
                    j +
                    "]) " +
                    b +
                    " |= 1u << " +
                    j +
                    ";"
            )
            .endBlock("}")
            .codeline("w.write(" + b + ", 1)")
            .endBlock("}");
    }

    private void decode(Mono.Type type, String target) {
        switch (type) {
            case Mono.Ref r -> writer.line(
                "if (auto e = " +
                    function("decode", r.instance()) +
                    "(r, " +
                    target +
                    "); !e) return e;"
            );
            case Mono.Bytes b -> writer.line(
                "if (auto e = r.read_bytes(" +
                    target +
                    ".data(), " +
                    b.size() +
                    "); !e) return e;"
            );
            case Mono.Bits b -> decodeBits(b.size(), target);
            case Mono.Array a -> {
                var x = local("x");

                writer.beginBlock("for (auto& " + x + " : " + target + ")");
                decode(a.element(), x);
                writer.endBlock("}");
            }
            case Mono.Slice s -> decodeSlice(s, target);
        }
    }

    private void decodeBits(int size, String target) {
        var bytes = (size + 7) / 8;

        if (size <= 64) {
            var x = local("x");

            writer
                .codeline("auto " + x + " = r.read(" + bytes + ")")
                .line(
                    "if (!" + x + ") return std::unexpected(" + x + ".error());"
                );

            if (size % 8 != 0) {
                writer.line(
                    "if (*" +
                        x +
                        " >> " +
                        size +
                        " != 0) " +
                        fail("invalid_bits")
                );
            }

            writer.codeline(
                target + " = static_cast<" + bits(size) + ">(*" + x + ")"
            );
            return;
        }

        var i = local("i");
        var j = local("j");
        var x = local("x");
        var bit = local("bit");

        writer
            .beginBlock(
                "for (std::size_t " +
                    i +
                    " = 0; " +
                    i +
                    " < " +
                    bytes +
                    "; " +
                    i +
                    "++)"
            )
            .codeline("auto " + x + " = r.read(1)")
            .line("if (!" + x + ") return std::unexpected(" + x + ".error());")
            .beginBlock(
                "for (std::size_t " + j + " = 0; " + j + " < 8; " + j + "++)"
            )
            .codeline("bool " + bit + " = (*" + x + " >> " + j + ") & 1")
            .beginBlock("if (8 * " + i + " + " + j + " < " + size + ")")
            .codeline(target + "[8 * " + i + " + " + j + "] = " + bit)
            .endBlock("} else if (" + bit + ") {")
            .ident()
            .line(fail("invalid_bits"))
            .endBlock("}")
            .endBlock("}")
            .endBlock("}");
    }

    // Elements are decoded into a local and moved in, which also works for std::vector<bool>.
    private void decodeSlice(Mono.Slice slice, String target) {
        var n = local("n");
        var min = layout.min(slice.element());

        writer.codeline(type(slice.length()) + " " + n + "{}");
        decode(slice.length(), n);

        // Every element takes at least `min` bytes, so a length the input cannot hold fails
        // before anything is allocated for it.
        if (min > 0) {
            writer.line(
                "if (" +
                    n +
                    " > r.bytes.size()" +
                    (min > 1 ? " / " + min : "") +
                    ") " +
                    fail("unexpected_end")
            );
        }

        writer.codeline(target + ".clear()");

        if (min > 0) {
            writer.codeline(target + ".reserve(" + n + ")");
        }

        var i = local("i");
        var x = local("x");

        writer.beginBlock(
            "for (std::size_t " +
                i +
                " = 0; " +
                i +
                " < " +
                n +
                "; " +
                i +
                "++)"
        );
        writer.codeline(type(slice.element()) + " " + x + "{}");
        decode(slice.element(), x);
        writer
            .codeline(target + ".push_back(std::move(" + x + "))")
            .endBlock("}");
    }

    // The tag is the index of the active variant.
    private void encodeUnion(Mono.Union union) {
        writer.beginBlock("switch (v.value.index())");

        for (int i = 0; i < union.variants().size(); i++) {
            writer.beginBlock("case " + i + ":");
            encode(
                union.tag(),
                "static_cast<" + type(union.tag()) + ">(" + i + ")"
            );
            encode(
                union.variants().get(i).type(),
                "std::get_if<" + i + ">(&v.value)->value"
            );
            writer.codeline("break").endBlock("}");
        }

        // Only a variant left valueless by an exception gets here.
        writer.line("default:").ident().line(fail("invalid_tag")).unident();
        writer.endBlock("}");
    }

    private void decodeUnion(Mono.Union union) {
        writer.codeline(type(union.tag()) + " tag{}");
        decode(union.tag(), "tag");
        writer.beginBlock("switch (tag)");

        for (int i = 0; i < union.variants().size(); i++) {
            var x = local("x");

            writer
                .beginBlock("case " + i + ":")
                .codeline("auto& " + x + " = v.value.emplace<" + i + ">()");
            decode(union.variants().get(i).type(), x + ".value");
            writer.codeline("break").endBlock("}");
        }

        writer.line("default:").ident().line(fail("invalid_tag")).unident();
        writer.endBlock("}");
    }
}

// >------------------------------------------------------- Java Code Generation

final class JavaCodeWriter extends CodeWriter<JavaCodeWriter> {

    JavaCodeWriter(String ident_unit) {
        super(ident_unit);
    }

    JavaCodeWriter packageDeclaration(String name) {
        return codeline("package " + name);
    }

    JavaCodeWriter beginClass(String modifiers, String name) {
        return beginBlock(modifiers + "class " + name);
    }

    JavaCodeWriter endClass() {
        return endBlock("}");
    }

    JavaCodeWriter beginSealedInterface(String modifiers, String name) {
        return beginBlock(modifiers + "sealed interface " + name);
    }

    JavaCodeWriter endInterface() {
        return endBlock("}");
    }

    // A record without a body, on one line when it has at most one component.
    JavaCodeWriter record(
        String modifiers,
        String name,
        List<String> components,
        String implemented
    ) {
        var head = modifiers + "record " + name + "(";
        var tail =
            ")" +
            (implemented != null ? " implements " + implemented : "") +
            " {}";

        if (components.size() <= 1) {
            return line(head + String.join("", components) + tail);
        }

        line(head).ident();

        for (int i = 0; i < components.size(); i++) {
            line(components.get(i) + (i < components.size() - 1 ? "," : ""));
        }

        return unident().line(tail);
    }
}

final class JavaCodeGenerator {

    static final Set<String> keywords = Set.of(
        "_",
        "abstract",
        "assert",
        "boolean",
        "break",
        "byte",
        "case",
        "catch",
        "char",
        "class",
        "const",
        "continue",
        "default",
        "do",
        "double",
        "else",
        "enum",
        "extends",
        "false",
        "final",
        "finally",
        "float",
        "for",
        "goto",
        "if",
        "implements",
        "import",
        "instanceof",
        "int",
        "interface",
        "long",
        "native",
        "new",
        "null",
        "package",
        "permits",
        "private",
        "protected",
        "public",
        "record",
        "return",
        "sealed",
        "short",
        "static",
        "strictfp",
        "super",
        "switch",
        "synchronized",
        "this",
        "throw",
        "throws",
        "transient",
        "true",
        "try",
        "var",
        "void",
        "volatile",
        "while",
        "yield"
    );

    static final Set<String> recordMethods = Set.of(
        "clone",
        "finalize",
        "getClass",
        "hashCode",
        "notify",
        "notifyAll",
        "toString",
        "wait"
    );

    static final Map<String, String> boxes = Map.of(
        "byte",
        "java.lang.Byte",
        "short",
        "java.lang.Short",
        "int",
        "java.lang.Integer",
        "long",
        "java.lang.Long",
        "float",
        "java.lang.Float",
        "double",
        "java.lang.Double",
        "boolean",
        "java.lang.Boolean"
    );

    private final String pkg;
    private final String ident;
    private final NameMangler mangler = new NameMangler(keywords, "Java");
    private final Map<Mono.Instance, String> natives = new HashMap<>();
    private final Map<String, String> holders = new HashMap<>();
    private final Map<Mono.Instance, String> names = new HashMap<>();

    // Types are always written fully qualified, which breaks if a class in scope has the name of
    // the first package segment, so no generated class may be called that or `java`.
    private final Set<String> reserved;

    JavaCodeGenerator(String pkg, String ident) {
        this.pkg = pkg;
        this.ident = ident;
        this.reserved = Set.of(pkg.split("\\.")[0], "java");
    }

    // Generates one file per module, `<package dirs>/<module>.java`, holding a class that
    // nests every instance of the module. Modules with nothing to emit get no file.
    Map<String, String> generate(Mono.Program program) {
        var modules = new LinkedHashMap<String, List<Mono.Declaration>>();

        for (var decl : program.declarations().values()) {
            modules
                .computeIfAbsent(decl.instance().name().module(), _ ->
                    new ArrayList<>()
                )
                .add(decl);

            if (decl instanceof Mono.Native n) {
                natives.put(n.instance(), nativeType(n));
            }
        }

        assignNames(modules);

        var files = new LinkedHashMap<String, String>();

        for (var entry : modules.entrySet()) {
            var emitted = entry
                .getValue()
                .stream()
                .filter(d -> !natives.containsKey(d.instance()))
                .toList();

            if (emitted.isEmpty()) {
                continue;
            }

            var holder = holders.get(entry.getKey());
            files.put(
                pkg.replace('.', '/') + "/" + holder + ".java",
                emitModule(holder, emitted)
            );
        }

        return files;
    }

    private static String renamed(String id, Set<String> reserved) {
        while (reserved.contains(id)) {
            id = id + "_";
        }

        return id;
    }

    private void assignNames(Map<String, List<Mono.Declaration>> modules) {
        var files = new HashMap<String, String>();

        for (var module : modules.keySet()) {
            var holder = renamed(
                mangler.identifier(pascal(NameMangler.words(module))),
                reserved
            );
            var other = files.putIfAbsent(holder.toLowerCase(), module);

            if (other != null) {
                throw new CodegenError(
                    "modules '" +
                        other +
                        "' and '" +
                        module +
                        "' both become Java file " +
                        holder +
                        ".java"
                );
            }

            holders.put(module, holder);
        }

        for (var entry : modules.entrySet()) {
            var holder = holders.get(entry.getKey());
            var nested = new HashSet<>(reserved);
            nested.add(holder);

            var taken = new HashMap<String, Mono.Instance>();

            for (var decl : entry.getValue()) {
                var instance = decl.instance();

                if (natives.containsKey(instance)) {
                    continue;
                }

                var name = renamed(
                    mangler.identifier(pascal(NameMangler.words(instance))),
                    nested
                );
                var other = taken.putIfAbsent(name, instance);

                if (other != null) {
                    throw new CodegenError(
                        "'" +
                            instanceToString(other) +
                            "' and '" +
                            instanceToString(instance) +
                            "' both become Java type " +
                            pkg +
                            "." +
                            holder +
                            "." +
                            name
                    );
                }

                names.put(instance, name);
            }
        }
    }

    private String qualified(Mono.Instance instance) {
        return (
            pkg +
            "." +
            holders.get(instance.name().module()) +
            "." +
            names.get(instance)
        );
    }

    private String type(Mono.Type type, boolean boxed) {
        return switch (type) {
            case Mono.Ref r when natives.containsKey(r.instance()) -> box(
                natives.get(r.instance()),
                boxed
            );
            case Mono.Ref r -> qualified(r.instance());
            case Mono.Bytes _ -> list("java.lang.Byte");
            case Mono.Bits b -> box(bits(b.size()), boxed);
            case Mono.Array a -> list(type(a.element(), true));
            case Mono.Slice s -> list(type(s.element(), true));
        };
    }

    // Java names follow its conventions: types are PascalCase and fields are camelCase. Words
    // keep their case past the first letter, so `IPv4` stays as it is.
    private static String pascal(List<String> words) {
        return words
            .stream()
            .map(w -> capitalize(w))
            .collect(Collectors.joining());
    }

    private static String camel(List<String> words) {
        var name = pascal(words);
        return name.isEmpty()
            ? name
            : Character.toLowerCase(name.charAt(0)) + name.substring(1);
    }

    private static String capitalize(String word) {
        return word.isEmpty()
            ? word
            : Character.toUpperCase(word.charAt(0)) + word.substring(1);
    }

    private static String box(String type, boolean boxed) {
        return boxed ? boxes.getOrDefault(type, type) : type;
    }

    private static String list(String element) {
        return "java.util.List<" + element + ">";
    }

    private static String bits(int size) {
        if (size <= 8) return "byte";
        if (size <= 16) return "short";
        if (size <= 32) return "int";
        if (size <= 64) return "long";
        return "java.util.BitSet";
    }

    private String nativeType(Mono.Native type) {
        return switch (type.kind() + " " + type.size()) {
            case "unsigned 1", "signed 1", "char 1" -> "byte";
            case "unsigned 2", "signed 2" -> "short";
            case "unsigned 4", "signed 4" -> "int";
            case "unsigned 8", "signed 8" -> "long";
            case "float 4" -> "float";
            case "float 8" -> "double";
            case "bool 1" -> "boolean";
            default -> throw noNativeType(type, "Java");
        };
    }

    private String emitModule(String holder, List<Mono.Declaration> decls) {
        var writer = new JavaCodeWriter(ident);

        writer.comment("Generated by bajtek. Do not edit.").newline();
        writer.packageDeclaration(pkg).newline();
        writer.beginClass("public final ", holder);
        writer.line("private " + holder + "() {}");

        for (var decl : decls) {
            writer.newline();

            switch (decl) {
                case Mono.Alias a -> emitAlias(writer, a);
                case Mono.Native _ -> throw new IllegalStateException(
                    "natives are Java primitives, so they are never emitted"
                );
                case Mono.Struct s -> emitStruct(writer, s);
                case Mono.Union u -> emitUnion(writer, holder, u);
            }
        }

        return writer.endClass().code();
    }

    private void emitAlias(JavaCodeWriter writer, Mono.Alias alias) {
        writer.record(
            "public ",
            names.get(alias.instance()),
            List.of(type(alias.target(), false) + " value"),
            null
        );
    }

    private void emitStruct(JavaCodeWriter writer, Mono.Struct struct) {
        var fields = mangler.memberNames(
            struct.instance(),
            struct
                .fields()
                .stream()
                .map(f -> camel(NameMangler.words(f.name())))
                .toList(),
            recordMethods
        );

        var components = new ArrayList<String>();

        for (int i = 0; i < fields.size(); i++) {
            components.add(
                type(struct.fields().get(i).type(), false) + " " + fields.get(i)
            );
        }

        writer.record(
            "public ",
            names.get(struct.instance()),
            components,
            null
        );
    }

    // A union is a sealed interface with one nested record per variant. Nested types cannot have
    // the name of a type enclosing them.
    private void emitUnion(
        JavaCodeWriter writer,
        String holder,
        Mono.Union union
    ) {
        if (union.variants().isEmpty()) {
            throw new CodegenError(
                "'" + instanceToString(union.instance()) + "' has no variants"
            );
        }

        var name = names.get(union.instance());
        var nested = new HashSet<>(reserved);
        nested.add(holder);
        nested.add(name);

        var variants = mangler.memberNames(
            union.instance(),
            union
                .variants()
                .stream()
                .map(v -> pascal(NameMangler.words(v.name())))
                .toList(),
            nested
        );

        writer.beginSealedInterface("public ", name);

        for (int i = 0; i < variants.size(); i++) {
            writer.record(
                "",
                variants.get(i),
                List.of(type(union.variants().get(i).type(), false) + " value"),
                name
            );
        }

        writer.endInterface();
    }
}

// >----------------------------------------------------------- AST Tree Printer

record TreeNode(String label, List<TreeNode> children) {}

TreeNode toTreeNode(Record node) {
    var label = new StringBuilder(node.getClass().getSimpleName());
    var children = new ArrayList<TreeNode>();
    TokenPos pos = null;

    for (var component : node.getClass().getRecordComponents()) {
        Object value;
        try {
            value = component.getAccessor().invoke(node);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }

        var name = component.getName();

        switch (value) {
            case null -> {
            }
            case TokenPos p -> pos = p;
            case Mono.Instance i -> label
                .append(" ")
                .append(instanceToString(i));
            case CanonicalName q -> label.append(" ").append(q);
            case Boolean b -> {
                if (b) label.append(" ").append(name);
            }
            case Mono.Arg a -> children.add(
                new TreeNode(name + ": " + monoToString(a), List.of())
            );
            case Record r -> {
                var child = toTreeNode(r);
                children.add(
                    new TreeNode(name + ": " + child.label(), child.children())
                );
            }
            case List<?> list when list.isEmpty() -> {
            }
            case List<?> list when (
                list.getFirst() instanceof Record
            ) -> children.add(
                new TreeNode(
                    name,
                    list
                        .stream()
                        .map(x -> toTreeNode((Record) x))
                        .toList()
                )
            );
            case List<?> list -> label.append(" ").append(list);
            case Map<?, ?> map when map.isEmpty() -> {
            }
            // Map values carry their own name, so only the values are shown.
            case Map<?, ?> map -> children.add(
                new TreeNode(
                    name,
                    map
                        .values()
                        .stream()
                        .map(x -> toTreeNode((Record) x))
                        .toList()
                )
            );
            default -> label.append(" ").append(value);
        }
    }

    if (pos != null) {
        label.append(" @").append(pos.line()).append(":").append(pos.column());
    }

    return new TreeNode(label.toString(), children);
}

void renderTree(TreeNode node, String prefix, boolean last, StringBuilder out) {
    out.append(prefix)
        .append(last ? "└─ " : "├─ ")
        .append(node.label())
        .append("\n");
    renderChildren(node, prefix + (last ? "   " : "│  "), out);
}

void renderChildren(TreeNode node, String prefix, StringBuilder out) {
    var children = node.children();

    for (int i = 0; i < children.size(); i++) {
        renderTree(children.get(i), prefix, i == children.size() - 1, out);
    }
}

String astToString(Record node) {
    var root = toTreeNode(node);
    var out = new StringBuilder(root.label()).append("\n");
    renderChildren(root, "", out);
    return out.toString();
}

// >----------------------------------------------------------------------- Main

enum CLIAction {
    AST,
    RESOLVE,
    MONO,
    LAYOUT,
    CPP,
    JAVA,
}

List<Ast.Module> loadModulesFromFile(String path) throws IOException {
    var file = Paths.get(path);
    var directory = file.getParent() != null ? file.getParent() : Paths.get("");
    return new ModuleLoader(directory).loadFile(file);
}

List<Ast.Module> loadModulesFromStdin() throws IOException {
    var source = new String(System.in.readAllBytes(), StandardCharsets.UTF_8);
    return new ModuleLoader(Paths.get("")).loadSource(source, "<stdin>");
}

void writeFiles(Path out, Map<String, String> files) throws IOException {
    for (var file : files.entrySet()) {
        var target = out.resolve(file.getKey());
        Files.createDirectories(target.getParent());
        Files.writeString(target, file.getValue());
        System.err.println("wrote " + target);
    }
}

void main(String[] args) throws IOException {
    CLIAction mode = CLIAction.RESOLVE;
    String path = null;
    String out = null;

    for (int i = 0; i < args.length; i++) {
        var arg = args[i];

        if (arg.equals("-o")) {
            if (++i == args.length) {
                System.err.println("-o needs an output directory");
                System.exit(1);
            }

            out = args[i];
        } else if (arg.equals("--ast")) {
            mode = CLIAction.AST;
        } else if (arg.equals("--resolve")) {
            mode = CLIAction.RESOLVE;
        } else if (arg.equals("--mono")) {
            mode = CLIAction.MONO;
        } else if (arg.equals("--layout")) {
            mode = CLIAction.LAYOUT;
        } else if (arg.equals("--cpp")) {
            mode = CLIAction.CPP;
        } else if (arg.equals("--java")) {
            mode = CLIAction.JAVA;
        } else if (path == null) {
            path = arg;
        } else {
            System.err.println("unexpected argument: " + arg);
            System.exit(1);
        }
    }

    if ((mode == CLIAction.CPP || mode == CLIAction.JAVA) && out == null) {
        System.err.println(
            "code generation needs an output directory, given with -o DIR"
        );
        System.exit(1);
    }

    try {
        var modules =
            path != null ? loadModulesFromFile(path) : loadModulesFromStdin();

        switch (mode) {
            case AST -> {
                for (var module : modules) {
                    System.out.println(astToString(module));
                }
            }
            case RESOLVE -> {
                var program = new Resolver().resolve(modules);
                System.out.println(astToString(program));
            }
            case MONO -> {
                var program = new Resolver().resolve(modules);
                new KindChecker().check(program);
                var mono = new Monomorphizer(program).monomorphize();

                System.out.println(astToString(mono));
            }
            case LAYOUT -> {
                var program = new Resolver().resolve(modules);
                new KindChecker().check(program);
                var mono = new Monomorphizer(program).monomorphize();
                var layout = new LayoutCalculator(mono).calculate();

                System.out.println(layoutToString(layout));
            }
            case CPP -> {
                var program = new Resolver().resolve(modules);
                new KindChecker().check(program);
                var mono = new Monomorphizer(program).monomorphize();
                var layout = new LayoutCalculator(mono).calculate();

                writeFiles(
                    Paths.get(out),
                    new CppCodeGenerator("bajtek", "    ").generate(
                        mono,
                        layout,
                        modules.getLast().name()
                    )
                );
            }
            case JAVA -> {
                var program = new Resolver().resolve(modules);
                new KindChecker().check(program);
                var mono = new Monomorphizer(program).monomorphize();
                // Codegen does not read the layout yet, but a schema without one gets no code.
                new LayoutCalculator(mono).calculate();

                writeFiles(
                    Paths.get(out),
                    new JavaCodeGenerator("bajtek", "    ").generate(mono)
                );
            }
        }
    } catch (SyntaxError | LayoutError | CodegenError e) {
        System.err.println(e.getMessage());
        System.exit(1);
    }
}
