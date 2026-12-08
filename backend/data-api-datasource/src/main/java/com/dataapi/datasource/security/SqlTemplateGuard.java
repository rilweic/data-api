package com.dataapi.datasource.security;

import com.dataapi.common.error.BusinessException;
import com.dataapi.common.error.ErrorCode;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NamedNodeMap;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

import javax.xml.parsers.DocumentBuilderFactory;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Guards MyBatis-style dynamic SQL templates before they reach MyBatis' OGNL evaluator.
 *
 * <p>MyBatis evaluates {@code test} and {@code collection} attributes with OGNL, which allows
 * static method access and arbitrary object graph navigation. Templates are authored by control-plane
 * users, so a template such as {@code <if test="@java.lang.Runtime@getRuntime()...">} would execute
 * code inside the data plane. This guard only permits a deliberately small expression grammar
 * (parameters, literals, comparisons, and/or/not, three safe collection methods) and only the dynamic
 * tags needed for read-only SELECT templates. {@code <bind>} is rejected because its {@code value} is
 * unrestricted OGNL. {@code <sql>} and {@code <include>} are rejected as well: they are resolved by
 * {@code XMLMapperBuilder} against mapper-level fragments, not by the standalone
 * {@code XMLLanguageDriver} script that the data plane builds, so accepting them would publish a
 * template that always fails at execution time.</p>
 *
 * <p>The guard validates the XML text that MyBatis actually reads, not the raw template string: XML
 * entity decoding happens before MyBatis evaluates {@code ${...}} text substitution, so a raw-string
 * check alone can be bypassed with {@code &#36;{...}}.</p>
 *
 * <p>The same class produces conservative static SQL statements from a template. The control plane
 * audits every {@code <choose>} branch before publishing, which avoids the old regex-strip approach
 * that silently turned {@code <foreach>} lists into a single placeholder and corrupted SQL containing
 * {@code <}/{@code >}.</p>
 */
public final class SqlTemplateGuard {

    private static final Set<String> ALLOWED_TAGS = Set.of(
            "script", "if", "choose", "when", "otherwise", "where", "trim", "foreach");
    private static final Set<String> SAFE_METHODS = Set.of("size", "isEmpty", "length");
    private static final Pattern TEMPLATE_TAG = Pattern.compile(
            "<\\s*(script|if|choose|when|otherwise|where|trim|foreach|bind|sql|include)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern PLACEHOLDER = Pattern.compile("#\\{[^}]*}");
    private static final Pattern SCRIPT_PREFIX = Pattern.compile("<\\s*script\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern WHITESPACE = Pattern.compile("[\\t\\r\\n ]+");
    private static final Pattern LEADING_CONNECTOR = Pattern.compile("^\\s*(and|or)\\b\\s*", Pattern.CASE_INSENSITIVE);
    private static final int MAX_CHOOSE_VARIANTS = 16;

    private SqlTemplateGuard() {
    }

    /**
     * Validates template structure, decoded text nodes and every OGNL expression embedded in it.
     */
    public static void validate(String template) {
        if (template == null || template.isBlank()) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "SQL 模板不能为空");
        }
        if (template.contains("${")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "SQL 模板不允许使用 ${} 拼接");
        }
        Document document = parseDocument(template);
        walkForValidation(document.getDocumentElement());
    }

    /**
     * Builds one audit-friendly static SQL statement from a template. Dynamic branches are flattened,
     * {@code <foreach>} is rendered once, and {@code #{...}} becomes the literal {@code 1} so that
     * {@code IN (1)} and {@code LIMIT 1} remain parseable by JSqlParser. For {@code <choose>} only the
     * first branch is rendered; publish-time checks must use {@link #toStaticSqlVariants(String)}.
     */
    public static String toStaticSql(String template) {
        return toStaticSqlVariants(template).get(0);
    }

    /**
     * Renders every {@code <choose>} branch combination into a separate static SQL statement so the
     * control plane can audit the tables of branches that are not taken at runtime.
     */
    public static List<String> toStaticSqlVariants(String template) {
        validate(template);
        Document document = parseDocument(template);
        Element root = document.getDocumentElement();

        List<Element> chooses = new ArrayList<>();
        collectChooses(root, chooses);
        List<List<Element>> branches = new ArrayList<>();
        long combinations = 1;
        for (Element choose : chooses) {
            List<Element> chooseBranches = directBranches(choose);
            branches.add(chooseBranches);
            if (!chooseBranches.isEmpty()) {
                combinations *= chooseBranches.size();
            }
            if (combinations > MAX_CHOOSE_VARIANTS) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "SQL 模板 <choose> 分支组合过多（最多 " + MAX_CHOOSE_VARIANTS + " 种）");
            }
        }

        List<Map<Element, Element>> selections = new ArrayList<>();
        if (chooses.isEmpty()) {
            selections.add(Map.of());
        } else {
            enumerateSelections(chooses, branches, 0, new LinkedHashMap<>(), selections);
        }

        Set<String> variants = new LinkedHashSet<>();
        for (Map<Element, Element> selection : selections) {
            StringBuilder out = new StringBuilder(template.length());
            renderChildren(root, out, selection);
            variants.add(normalize(out));
        }
        return new ArrayList<>(variants);
    }

    private static Document parseDocument(String template) {
        String xml = SCRIPT_PREFIX.matcher(template).lookingAt()
                ? template
                : "<script>" + template + "</script>";
        try {
            DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
            factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
            factory.setXIncludeAware(false);
            factory.setExpandEntityReferences(false);
            factory.setNamespaceAware(false);
            return factory.newDocumentBuilder()
                    .parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "SQL 模板不是合法 XML（比较符请使用 &lt; / &gt;）: " + e.getMessage());
        }
    }

    private static void walkForValidation(Element element) {
        String tag = element.getTagName().toLowerCase(Locale.ROOT);
        if (!ALLOWED_TAGS.contains(tag)) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不支持的动态 SQL 标签 <" + element.getTagName() + ">");
        }
        switch (tag) {
            case "if", "when" -> {
                String test = element.getAttribute("test");
                if (test.isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID,
                            "<" + tag + "> 必须包含 test 表达式");
                }
                validateExpression(test);
            }
            case "foreach" -> {
                String collection = element.getAttribute("collection");
                if (collection.isBlank()) {
                    throw new BusinessException(ErrorCode.PARAM_INVALID, "<foreach> 必须指定 collection");
                }
                validateExpression(collection);
                validateIdentifierAttribute(element, "item", true);
                validateIdentifierAttribute(element, "index", false);
            }
            default -> {
                // No OGNL-bearing attributes on the remaining allowed tags.
            }
        }
        checkAttributeText(element);
        NodeList children = element.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (child.getNodeType() == Node.TEXT_NODE || child.getNodeType() == Node.CDATA_SECTION_NODE) {
                checkSqlText(child.getNodeValue(), element);
            } else if (child instanceof Element childElement) {
                walkForValidation(childElement);
            }
        }
    }

    private static void checkAttributeText(Element element) {
        NamedNodeMap attributes = element.getAttributes();
        for (int i = 0; i < attributes.getLength(); i++) {
            Node attribute = attributes.item(i);
            String value = attribute.getNodeValue();
            if (value != null && value.contains("${")) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "SQL 模板属性中不允许使用 ${} 拼接: " + attribute.getNodeName());
            }
        }
    }

    /**
     * MyBatis performs text substitution on the decoded text node, so the decoded value is what must be
     * checked. Checking the raw template string alone misses {@code &#36;{...}} and CDATA payloads.
     */
    private static void checkSqlText(String text, Element element) {
        if (text != null && text.contains("${")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "SQL 模板文本中不允许使用 ${} 拼接（XML 实体解码后检测）: <" + element.getTagName() + ">");
        }
    }

    private static void validateIdentifierAttribute(Element element, String name, boolean required) {
        String value = element.getAttribute(name);
        if (value.isBlank()) {
            if (required) {
                throw new BusinessException(ErrorCode.PARAM_INVALID,
                        "<" + element.getTagName() + "> 必须指定 " + name);
            }
            return;
        }
        if (!value.matches("[A-Za-z_][A-Za-z0-9_]*")) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "<" + element.getTagName() + "> 的 " + name + " 不是合法标识符: " + value);
        }
    }

    private static void validateExpression(String expression) {
        if (expression.length() > 1024) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "动态 SQL 表达式过长（最多 1024 字符）");
        }
        long nesting = expression.chars().filter(c -> c == '(' || c == '!').count();
        if (nesting > 64) {
            throw new BusinessException(ErrorCode.PARAM_INVALID, "动态 SQL 表达式嵌套过深（最多 64 层）");
        }
        new ExpressionParser(expression).parse();
    }

    private static void collectChooses(Node node, List<Element> chooses) {
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node child = children.item(i);
            if (!(child instanceof Element element)) {
                continue;
            }
            if ("choose".equals(element.getTagName().toLowerCase(Locale.ROOT))) {
                chooses.add(element);
            }
            collectChooses(element, chooses);
        }
    }

    private static List<Element> directBranches(Element choose) {
        List<Element> result = new ArrayList<>();
        NodeList children = choose.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element child) {
                String tag = child.getTagName().toLowerCase(Locale.ROOT);
                if ("when".equals(tag) || "otherwise".equals(tag)) {
                    result.add(child);
                }
            }
        }
        return result;
    }

    private static void enumerateSelections(List<Element> chooses,
                                            List<List<Element>> branches,
                                            int index,
                                            Map<Element, Element> current,
                                            List<Map<Element, Element>> out) {
        if (index == chooses.size()) {
            out.add(new LinkedHashMap<>(current));
            return;
        }
        List<Element> chooseBranches = branches.get(index);
        if (chooseBranches.isEmpty()) {
            enumerateSelections(chooses, branches, index + 1, current, out);
            return;
        }
        for (Element branch : chooseBranches) {
            current.put(chooses.get(index), branch);
            enumerateSelections(chooses, branches, index + 1, current, out);
        }
        current.remove(chooses.get(index));
    }

    private static void renderChildren(Node node, StringBuilder out, Map<Element, Element> selection) {
        NodeList children = node.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            renderNode(children.item(i), out, selection);
        }
    }

    private static void renderNode(Node node, StringBuilder out, Map<Element, Element> selection) {
        if (node.getNodeType() == Node.TEXT_NODE || node.getNodeType() == Node.CDATA_SECTION_NODE) {
            out.append(node.getNodeValue());
            return;
        }
        if (!(node instanceof Element element)) {
            return;
        }
        String tag = element.getTagName().toLowerCase(Locale.ROOT);
        switch (tag) {
            case "script", "if" -> renderChildren(element, out, selection);
            case "choose" -> {
                Element selected = selection.get(element);
                if (selected != null) {
                    renderChildren(selected, out, selection);
                } else {
                    renderFirstBranch(element, out, selection);
                }
            }
            case "where" -> renderWhere(element, out, selection);
            case "trim" -> renderTrim(element, out, selection);
            case "foreach" -> renderForeach(element, out, selection);
            default -> renderChildren(element, out, selection);
        }
    }

    private static void renderFirstBranch(Element choose, StringBuilder out, Map<Element, Element> selection) {
        NodeList children = choose.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            if (children.item(i) instanceof Element child) {
                String tag = child.getTagName().toLowerCase(Locale.ROOT);
                if ("when".equals(tag) || "otherwise".equals(tag)) {
                    renderChildren(child, out, selection);
                    return;
                }
            }
        }
    }

    private static void renderWhere(Element where, StringBuilder out, Map<Element, Element> selection) {
        StringBuilder body = new StringBuilder();
        renderChildren(where, body, selection);
        String content = body.toString();
        String stripped;
        do {
            stripped = content;
            content = LEADING_CONNECTOR.matcher(content).replaceFirst("");
        } while (!stripped.equals(content));
        if (!content.isBlank()) {
            out.append(" WHERE ").append(content);
        }
    }

    private static void renderTrim(Element trim, StringBuilder out, Map<Element, Element> selection) {
        StringBuilder body = new StringBuilder();
        renderChildren(trim, body, selection);
        String content = body.toString();
        content = stripOverrides(content, trim.getAttribute("prefixOverrides"), true);
        content = stripOverrides(content, trim.getAttribute("suffixOverrides"), false);
        out.append(trim.getAttribute("prefix")).append(content).append(trim.getAttribute("suffix"));
    }

    private static String stripOverrides(String content, String overrides, boolean prefix) {
        if (overrides.isBlank()) {
            return content;
        }
        for (String token : overrides.split("\\|")) {
            String candidate = token.trim();
            if (candidate.isEmpty()) {
                continue;
            }
            if (prefix && content.regionMatches(true, skipLeadingWhitespace(content), candidate, 0,
                    candidate.length())) {
                return content.substring(skipLeadingWhitespace(content) + candidate.length());
            }
            if (!prefix && content.trim().toLowerCase(Locale.ROOT)
                    .endsWith(candidate.toLowerCase(Locale.ROOT))) {
                return content.trim().substring(0, content.trim().length() - candidate.length());
            }
        }
        return content;
    }

    private static int skipLeadingWhitespace(String value) {
        int i = 0;
        while (i < value.length() && Character.isWhitespace(value.charAt(i))) {
            i++;
        }
        return i;
    }

    private static void renderForeach(Element foreach, StringBuilder out, Map<Element, Element> selection) {
        StringBuilder body = new StringBuilder();
        renderChildren(foreach, body, selection);
        out.append(foreach.getAttribute("open")).append(body).append(foreach.getAttribute("close"));
    }

    private static String normalize(CharSequence sql) {
        return WHITESPACE.matcher(PLACEHOLDER.matcher(sql).replaceAll("1")).replaceAll(" ").trim();
    }

    /**
     * Recursive-descent parser for the permitted OGNL subset.
     */
    private static final class ExpressionParser {
        private final String source;
        private int pos;

        private ExpressionParser(String source) {
            this.source = source;
        }

        private void parse() {
            parseOr();
            skipWhitespace();
            if (pos < source.length()) {
                fail("无法识别的表达式片段");
            }
        }

        private void parseOr() {
            parseAnd();
            while (matchWord("or") || matchSymbol("||")) {
                parseAnd();
            }
        }

        private void parseAnd() {
            parseUnary();
            while (matchWord("and") || matchSymbol("&&")) {
                parseUnary();
            }
        }

        private void parseUnary() {
            if (matchWord("not") || matchSymbol("!")) {
                parseUnary();
                return;
            }
            parseComparison();
        }

        private void parseComparison() {
            parsePrimary();
            skipWhitespace();
            if (matchSymbol("==") || matchSymbol("!=") || matchSymbol(">=")
                    || matchSymbol("<=") || matchSymbol(">") || matchSymbol("<")) {
                parsePrimary();
            }
        }

        private void parsePrimary() {
            skipWhitespace();
            if (pos >= source.length()) {
                fail("表达式不完整");
            }
            char c = source.charAt(pos);
            if (c == '(') {
                pos++;
                parseOr();
                expect(')');
                return;
            }
            if (c == '\'' || c == '"') {
                readString();
                return;
            }
            if (c == '-' || Character.isDigit(c)) {
                readNumber();
                return;
            }
            if (Character.isJavaIdentifierStart(c)) {
                String word = readIdentifier();
                if ("true".equalsIgnoreCase(word) || "false".equalsIgnoreCase(word)
                        || "null".equalsIgnoreCase(word)) {
                    return;
                }
                parsePathTail();
                return;
            }
            fail("不支持的字符");
        }

        private void parsePathTail() {
            while (true) {
                skipWhitespace();
                if (pos >= source.length()) {
                    return;
                }
                char c = source.charAt(pos);
                if (c == '.') {
                    pos++;
                    String name = readIdentifier();
                    skipWhitespace();
                    if (pos < source.length() && source.charAt(pos) == '(') {
                        if (!SAFE_METHODS.contains(name)) {
                            fail("不允许调用方法 " + name);
                        }
                        pos++;
                        skipWhitespace();
                        expect(')');
                        continue;
                    }
                    continue;
                }
                if (c == '[') {
                    pos++;
                    skipWhitespace();
                    if (pos < source.length() && (source.charAt(pos) == '\'' || source.charAt(pos) == '"')) {
                        readString();
                    } else {
                        readNumber();
                    }
                    expect(']');
                    continue;
                }
                return;
            }
        }

        private String readIdentifier() {
            skipWhitespace();
            int start = pos;
            if (pos >= source.length() || !Character.isJavaIdentifierStart(source.charAt(pos))) {
                fail("期望标识符");
            }
            pos++;
            while (pos < source.length() && Character.isJavaIdentifierPart(source.charAt(pos))) {
                pos++;
            }
            return source.substring(start, pos);
        }

        private void readNumber() {
            skipWhitespace();
            if (pos < source.length() && (source.charAt(pos) == '-' || source.charAt(pos) == '+')) {
                pos++;
            }
            int start = pos;
            while (pos < source.length() && Character.isDigit(source.charAt(pos))) {
                pos++;
            }
            if (pos < source.length() && source.charAt(pos) == '.') {
                pos++;
                while (pos < source.length() && Character.isDigit(source.charAt(pos))) {
                    pos++;
                }
            }
            if (pos == start) {
                fail("期望数字");
            }
        }

        private void readString() {
            char quote = source.charAt(pos++);
            StringBuilder value = new StringBuilder();
            while (pos < source.length()) {
                char c = source.charAt(pos++);
                if (c == '\\' && pos < source.length()) {
                    value.append(source.charAt(pos++));
                    continue;
                }
                if (c == quote) {
                    return;
                }
                value.append(c);
            }
            fail("字符串未闭合");
        }

        private boolean matchWord(String word) {
            skipWhitespace();
            if (pos + word.length() > source.length()) {
                return false;
            }
            if (!source.regionMatches(true, pos, word, 0, word.length())) {
                return false;
            }
            int end = pos + word.length();
            if (end < source.length() && Character.isJavaIdentifierPart(source.charAt(end))) {
                return false;
            }
            pos = end;
            return true;
        }

        private boolean matchSymbol(String symbol) {
            skipWhitespace();
            if (!source.startsWith(symbol, pos)) {
                return false;
            }
            pos += symbol.length();
            return true;
        }

        private void expect(char expected) {
            skipWhitespace();
            if (pos >= source.length() || source.charAt(pos) != expected) {
                fail("期望 '" + expected + "'");
            }
            pos++;
        }

        private void skipWhitespace() {
            while (pos < source.length() && Character.isWhitespace(source.charAt(pos))) {
                pos++;
            }
        }

        private void fail(String message) {
            throw new BusinessException(ErrorCode.PARAM_INVALID,
                    "不安全的 SQL 模板表达式 [" + source + "]: " + message);
        }
    }
}
