/*
 * Copyright 2025-2026 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.sarhan.springformat.inspection;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import com.intellij.codeInsight.AnnotationUtil;
import com.intellij.codeInspection.AbstractBaseJavaLocalInspectionTool;
import com.intellij.codeInspection.LocalQuickFix;
import com.intellij.codeInspection.LocalQuickFixOnPsiElement;
import com.intellij.codeInspection.ProblemDescriptor;
import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.project.Project;
import com.intellij.psi.JavaElementVisitor;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.JavaTokenType;
import com.intellij.psi.JavaRecursiveElementWalkingVisitor;
import com.intellij.psi.PsiAnnotation;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiCodeBlock;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiConditionalExpression;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.PsiExpression;
import com.intellij.psi.PsiField;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.PsiMethodCallExpression;
import com.intellij.psi.PsiModifier;
import com.intellij.psi.PsiModifierList;
import com.intellij.psi.PsiParenthesizedExpression;
import com.intellij.psi.PsiPolyadicExpression;
import com.intellij.psi.PsiRecordComponent;
import com.intellij.psi.PsiReferenceExpression;
import com.intellij.psi.PsiType;
import com.intellij.psi.PsiTypeCastExpression;
import com.sarhan.lombok.LombokAnnotationUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Flags log statements that write personal data or secrets (DSGVO/GDPR Art. 5 and 32).
 * <p>
 * Exact word matching on identifiers is the intended detector here: no type says "this String is a
 * password", so the head noun of the variable, field or accessor name is the only signal available.
 *
 * @author Akmal Sarhan
 */
public class SpringLogSensitiveDataInspection extends AbstractBaseJavaLocalInspectionTool {

    private static final Map<String, Set<String>> LOG_METHODS = Map.of(
            "org.apache.logging.log4j.Logger",
            Set.of("trace", "debug", "info", "warn", "error", "fatal", "log"),
            "org.apache.commons.logging.Log",
            Set.of("trace", "debug", "info", "warn", "error", "fatal"),
            "java.util.logging.Logger",
            Set.of("finest", "finer", "fine", "config", "info", "warning", "severe", "log"));

    private static final Set<String> SENSITIVE_TERMS = Set.of(
            // secrets
            "password", "passwd", "pwd", "passphrase", "passwort", "kennwort", "secret", "credential",
            "credentials", "apikey", "secretkey", "privatekey", "accesstoken", "refreshtoken", "idtoken",
            "authtoken", "bearertoken", "sessiontoken", "sessionid", "jwt", "authorization",
            "authorizationheader",
            // personal data
            "email", "emailaddress", "phone", "phonenumber", "mobilenumber", "telephone", "dateofbirth",
            "birthdate", "birthday", "geburtsdatum", "firstname", "lastname", "fullname", "surname", "iban",
            "accountnumber", "cardnumber", "creditcard", "cvv", "cvc", "ssn", "socialsecuritynumber", "taxid",
            "passportnumber", "nationalid", "homeaddress", "postaladdress", "streetaddress");

    private static final Set<String> REDACTION_MARKERS = Set.of(
            "masked", "hashed", "redacted", "encrypted", "encoded", "anonymized", "pseudonymized",
            "obfuscated");

    private static final String REDACTED_LITERAL = "\"[REDACTED]\"";

    @Override
    @NotNull
    public PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        if (!SpringInspectionUtil.isInJavaFile(holder.getFile())) {
            return PsiElementVisitor.EMPTY_VISITOR;
        }
        return new JavaElementVisitor() {
            @Override
            public void visitMethodCallExpression(@NotNull PsiMethodCallExpression call) {
                super.visitMethodCallExpression(call);
                if (!isLogCall(call)) {
                    return;
                }
                List<PsiExpression> leaves = new ArrayList<>();
                for (PsiExpression arg : call.getArgumentList().getExpressions()) {
                    collectLeaves(arg, leaves);
                }
                for (PsiExpression leaf : leaves) {
                    String name = leafName(leaf);
                    if (name != null && isSensitiveName(name)) {
                        holder.registerProblem(leaf,
                                "Log statement writes sensitive data '" + leaf.getText()
                                        + "' (DSGVO/GDPR); remove or mask it",
                                ProblemHighlightType.ERROR,
                                new RedactArgumentFix());
                        continue;
                    }
                    PsiClass type = SpringInspectionUtil.resolvedClass(leaf.getType());
                    SensitiveField found = type == null ? null : sensitiveFieldInToString(type);
                    if (found != null) {
                        LocalQuickFix redact = new RedactArgumentFix();
                        holder.registerProblem(leaf,
                                "Log statement writes '" + leaf.getText() + "' whose toString() includes sensitive field '"
                                        + found.field().getName() + "' (DSGVO/GDPR); exclude it from toString() or log an id",
                                ProblemHighlightType.ERROR,
                                found.lombokGenerated() && found.field().isWritable()
                                        ? new LocalQuickFix[] {redact, new ExcludeFromToStringFix(found.field())}
                                        : new LocalQuickFix[] {redact});
                    }
                }
            }
        };
    }

    private record SensitiveField(PsiField field, boolean lombokGenerated) {
    }

    /** First sensitive field that the toString() of {@code c} prints, or null. Inherited toString() is not followed. */
    private static @Nullable SensitiveField sensitiveFieldInToString(PsiClass c) {
        for (PsiMethod method : c.findMethodsByName("toString", false)) {
            if (method.isPhysical() && method.getParameterList().isEmpty()) {
                PsiCodeBlock body = method.getBody();
                if (body == null) {
                    return null;
                }
                Set<PsiElement> referenced = new HashSet<>();
                body.accept(new JavaRecursiveElementWalkingVisitor() {
                    @Override
                    public void visitReferenceExpression(@NotNull PsiReferenceExpression ref) {
                        super.visitReferenceExpression(ref);
                        PsiElement target = ref.resolve();
                        if (target instanceof PsiField) {
                            referenced.add(target);
                        }
                    }
                });
                return firstSensitive(c.getFields(), referenced::contains, false);
            }
        }
        PsiAnnotation toString = LombokAnnotationUtil.findAnnotation(c, "lombok.ToString", "ToString");
        if (toString != null || LombokAnnotationUtil.hasData(c)
                || LombokAnnotationUtil.hasAnnotation(c, "lombok.Value", "Value")) {
            if (toString != null && (toString.findDeclaredAttributeValue("exclude") != null
                    || toString.findDeclaredAttributeValue("of") != null)) {
                // shortcut: legacy exclude/of attributes are not evaluated, upgrade if they show up in real projects
                return null;
            }
            boolean onlyIncluded = toString != null
                    && Boolean.TRUE.equals(AnnotationUtil.getBooleanAttributeValue(toString, "onlyExplicitlyIncluded"));
            return firstSensitive(c.getFields(), f -> !f.hasModifierProperty(PsiModifier.STATIC)
                    && (onlyIncluded
                            ? LombokAnnotationUtil.hasToStringInclude(f.getModifierList())
                            : !LombokAnnotationUtil.hasToStringExclude(f.getModifierList())), true);
        }
        if (c.isRecord()) {
            for (PsiRecordComponent component : c.getRecordComponents()) {
                if (isSensitiveName(component.getName())) {
                    PsiField field = c.findFieldByName(component.getName(), false);
                    return field == null ? null : new SensitiveField(field, false);
                }
            }
        }
        return null;
    }

    private static @Nullable SensitiveField firstSensitive(PsiField[] fields, Predicate<PsiField> printed,
            boolean lombokGenerated) {
        for (PsiField field : fields) {
            if (isSensitiveName(field.getName()) && printed.test(field)) {
                return new SensitiveField(field, lombokGenerated);
            }
        }
        return null;
    }

    private static boolean isLogCall(PsiMethodCallExpression call) {
        if (SpringSlf4jStringConcatenationInspection.isLogMethodCall(call)) {
            return true;
        }
        String name = call.getMethodExpression().getReferenceName();
        if (name == null) {
            return false;
        }
        PsiMethod method = call.resolveMethod();
        if (method != null) {
            PsiClass containing = method.getContainingClass();
            String fqn = containing == null ? null : containing.getQualifiedName();
            if (fqn != null && LOG_METHODS.getOrDefault(fqn, Set.of()).contains(name)) {
                return true;
            }
        }
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        PsiType type = qualifier == null ? null : qualifier.getType();
        String canonical = type == null ? null : type.getCanonicalText();
        return canonical != null && LOG_METHODS.getOrDefault(canonical, Set.of()).contains(name);
    }

    private static void collectLeaves(PsiExpression expr, List<PsiExpression> out) {
        if (expr instanceof PsiParenthesizedExpression paren) {
            collectLeaves(paren.getExpression(), out);
        } else if (expr instanceof PsiTypeCastExpression cast) {
            collectLeaves(cast.getOperand(), out);
        } else if (expr instanceof PsiConditionalExpression cond) {
            collectLeaves(cond.getThenExpression(), out);
            collectLeaves(cond.getElseExpression(), out);
        } else if (expr instanceof PsiPolyadicExpression poly) {
            if (poly.getOperationTokenType() == JavaTokenType.PLUS) {
                for (PsiExpression operand : poly.getOperands()) {
                    collectLeaves(operand, out);
                }
            }
        } else if (expr instanceof PsiReferenceExpression
                || expr instanceof PsiMethodCallExpression call && call.getArgumentList().isEmpty()) {
            out.add(expr);
        }
    }

    private static String leafName(PsiExpression leaf) {
        if (leaf instanceof PsiReferenceExpression ref) {
            return ref.getReferenceName();
        }
        if (leaf instanceof PsiMethodCallExpression call) {
            String name = call.getMethodExpression().getReferenceName();
            if (name != null && name.length() > 3 && name.startsWith("get")
                    && Character.isUpperCase(name.charAt(3))) {
                return name.substring(3);
            }
            return name;
        }
        return null;
    }

    static boolean isSensitiveName(String identifier) {
        List<String> words = splitWords(identifier);
        for (int k = 1; k <= 3 && k <= words.size(); k++) {
            int start = words.size() - k;
            if (!SENSITIVE_TERMS.contains(String.join("", words.subList(start, words.size())))) {
                continue;
            }
            return words.subList(0, start).stream().noneMatch(REDACTION_MARKERS::contains);
        }
        return false;
    }

    private static List<String> splitWords(String identifier) {
        String trimmed = identifier.replaceAll("\\d+$", "");
        List<String> words = new ArrayList<>();
        for (String part : trimmed.split("_")) {
            for (String word : part.split("(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])")) {
                if (!word.isEmpty()) {
                    words.add(word.toLowerCase(Locale.ROOT));
                }
            }
        }
        return words;
    }

    private static final class ExcludeFromToStringFix extends LocalQuickFixOnPsiElement {

        private final String fieldName;

        ExcludeFromToStringFix(PsiField field) {
            super(field);
            this.fieldName = field.getName();
        }

        @Override
        @NotNull
        public String getText() {
            return "Exclude '" + this.fieldName + "' from toString()";
        }

        @Override
        @NotNull
        public String getFamilyName() {
            return "Exclude field from toString()";
        }

        @Override
        public void invoke(@NotNull Project project, @NotNull PsiFile file, @NotNull PsiElement startElement,
                @NotNull PsiElement endElement) {
            if (!(startElement instanceof PsiField field) || field.getContainingClass() == null) {
                return;
            }
            PsiModifierList modifiers = field.getModifierList();
            if (modifiers == null || LombokAnnotationUtil.hasToStringExclude(modifiers)) {
                return;
            }
            PsiClass fieldClass = field.getContainingClass();
            modifiers.addBefore(JavaPsiFacade.getElementFactory(project)
                    .createAnnotationFromText("@ToString.Exclude", field), modifiers.getFirstChild());
            LombokAnnotationUtil.ensureImport(project, fieldClass, "lombok.ToString");
            PsiDocumentManager.getInstance(project).commitAllDocuments();
            LombokAnnotationUtil.reformatSafely(project, fieldClass);
        }
    }

    private static final class RedactArgumentFix implements LocalQuickFix {

        @Override
        @NotNull
        public String getFamilyName() {
            return "Redact sensitive log argument";
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiElement element = descriptor.getPsiElement();
            if (element == null || !element.isValid()) {
                return;
            }
            element.replace(JavaPsiFacade.getElementFactory(project)
                    .createExpressionFromText(REDACTED_LITERAL, element));
        }
    }
}
