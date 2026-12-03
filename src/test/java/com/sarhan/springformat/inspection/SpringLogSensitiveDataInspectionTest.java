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

import com.intellij.testFramework.fixtures.BasePlatformTestCase;

/**
 * @author Akmal Sarhan
 */
public class SpringLogSensitiveDataInspectionTest extends BasePlatformTestCase {

    private static final String LOGGER_STUB = """
            package org.slf4j;
            public interface Logger {
                void info(String msg);
                void info(String format, Object arg);
                void info(String format, Object... args);
                void warn(String msg);
                void warn(String format, Object arg);
                void debug(String msg);
                void debug(String format, Object arg);
            }
            """;

    private static final String COMMONS_LOG_STUB = """
            package org.apache.commons.logging;
            public interface Log {
                void info(Object message);
                void warn(Object message);
            }
            """;

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        this.myFixture.addFileToProject("org/slf4j/Logger.java", LOGGER_STUB);
        this.myFixture.addFileToProject("org/apache/commons/logging/Log.java", COMMONS_LOG_STUB);
        this.myFixture.enableInspections(new SpringLogSensitiveDataInspection());
    }

    private void assertNoSensitiveLogProblems() {
        // light fixture has no JDK, so unrelated "cannot resolve" errors exist; only inspect our own
        long count = this.myFixture.doHighlighting().stream()
                .filter(h -> h.getDescription() != null && h.getDescription().startsWith("Log statement writes"))
                .count();
        assertEquals(0, count);
    }

    public void testFlagsPasswordParameter() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class Sample {
                    private final Logger log = null;
                    void login(String password) {
                        log.info("login {}", <error descr="Log statement writes sensitive data 'password' (DSGVO/GDPR); remove or mask it">password</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsGetterAndRecordAccessor() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class User {
                    String getEmail() { return ""; }
                }
                record Account(String iban) { }
                class Sample {
                    private final Logger log = null;
                    void t(User user, Account account) {
                        log.info("email {}", <error descr="Log statement writes sensitive data 'user.getEmail()' (DSGVO/GDPR); remove or mask it">user.getEmail()</error>);
                        log.info("iban {}", <error descr="Log statement writes sensitive data 'account.iban()' (DSGVO/GDPR); remove or mask it">account.iban()</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsConcatenationConstantAndDateOfBirth() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class Sample {
                    private static final String API_KEY = "k";
                    private final Logger log = null;
                    void t(String password, String dateOfBirth) {
                        log.info("pw=" + <error descr="Log statement writes sensitive data 'password' (DSGVO/GDPR); remove or mask it">password</error>);
                        log.debug("key {}", <error descr="Log statement writes sensitive data 'API_KEY' (DSGVO/GDPR); remove or mask it">API_KEY</error>);
                        log.info("dob {}", <error descr="Log statement writes sensitive data 'dateOfBirth' (DSGVO/GDPR); remove or mask it">dateOfBirth</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsCommonsLogging() {
        this.myFixture.configureByText("Sample.java", """
                import org.apache.commons.logging.Log;
                class Sample {
                    private final Log log = null;
                    void t(String accessToken) {
                        log.info(<error descr="Log statement writes sensitive data 'accessToken' (DSGVO/GDPR); remove or mask it">accessToken</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsLombokSlf4j() {
        this.myFixture.configureByText("Sample.java", """
                import lombok.extern.slf4j.Slf4j;
                @Slf4j
                class Sample {
                    void t(String secret) {
                        log.warn(<error descr="Log statement writes sensitive data 'secret' (DSGVO/GDPR); remove or mask it">secret</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testDoesNotFlagSafeNames() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class Sample {
                    private final Logger log = null;
                    void t(Object passwordEncoder, int tokenCount, String nextPageToken, String maskedEmail,
                            String password, String username) {
                        log.info("a {}", passwordEncoder);
                        log.info("b {}", tokenCount);
                        log.info("c {}", nextPageToken);
                        log.info("d {}", maskedEmail);
                        log.info("e {}", mask(password));
                        log.info("f {}", password.length());
                        log.info("g {}", username);
                    }
                    String mask(String s) { return "***"; }
                }
                """);
        assertNoSensitiveLogProblems();
    }

    public void testDoesNotFlagNonLoggerCall() {
        this.myFixture.configureByText("Sample.java", """
                class Other {
                    void info(String s) { }
                }
                class Sample {
                    void t(Other other, String password) {
                        other.info(password);
                    }
                }
                """);
        assertNoSensitiveLogProblems();
    }

    public void testQuickFixRedactsArgument() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class Sample {
                    private final Logger log = null;
                    void t(String password) {
                        log.info("pw={}", <error descr="Log statement writes sensitive data 'password' (DSGVO/GDPR); remove or mask it">pass<caret>word</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
        this.myFixture.launchAction(this.myFixture.findSingleIntention("Redact sensitive log argument"));
        String text = this.myFixture.getFile().getText();
        assertTrue("expected redacted literal, got: " + text, text.contains("log.info(\"pw={}\", \"[REDACTED]\");"));
    }

    public void testFlagsLoggingWholeLombokDataEntity() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                @interface Data { }
                @interface ToString {
                    boolean onlyExplicitlyIncluded() default false;
                    @interface Exclude { }
                    @interface Include { }
                }
                @Data
                class User {
                    String name;
                    String password;
                }
                class Sample {
                    private final Logger log = null;
                    void t(User user) {
                        log.info("{}", <error descr="Log statement writes 'user' whose toString() includes sensitive field 'password' (DSGVO/GDPR); exclude it from toString() or log an id">user</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsLoggingWholeRecord() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                record Customer(String name, String email) { }
                class Sample {
                    private final Logger log = null;
                    void t(Customer customer) {
                        log.info("{}", <error descr="Log statement writes 'customer' whose toString() includes sensitive field 'email' (DSGVO/GDPR); exclude it from toString() or log an id">customer</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsExplicitToStringPrintingSensitiveField() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                class User {
                    long id;
                    String email;
                    @Override
                    public String toString() {
                        return "User{id=" + id + ", email=" + email + "}";
                    }
                }
                class Sample {
                    private final Logger log = null;
                    void t(User user) {
                        log.info("{}", <error descr="Log statement writes 'user' whose toString() includes sensitive field 'email' (DSGVO/GDPR); exclude it from toString() or log an id">user</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testFlagsEntityInStringConcatenation() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                @interface Data { }
                @interface ToString {
                    boolean onlyExplicitlyIncluded() default false;
                    @interface Exclude { }
                    @interface Include { }
                }
                @Data
                class User {
                    String password;
                }
                class Sample {
                    private final Logger log = null;
                    void t(User user) {
                        log.info("user=" + <error descr="Log statement writes 'user' whose toString() includes sensitive field 'password' (DSGVO/GDPR); exclude it from toString() or log an id">user</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
    }

    public void testDoesNotFlagWholeObjectWithoutSensitiveToString() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                @interface Data { }
                @interface ToString {
                    boolean onlyExplicitlyIncluded() default false;
                    @interface Exclude { }
                    @interface Include { }
                }
                class Plain {
                    String password;
                }
                @Data
                class Excluded {
                    String name;
                    @ToString.Exclude
                    String password;
                }
                @Data
                @ToString(onlyExplicitlyIncluded = true)
                class OnlyName {
                    @ToString.Include
                    String name;
                    String password;
                }
                class IdOnly {
                    long id;
                    String password;
                    @Override
                    public String toString() {
                        return "IdOnly{id=" + id + "}";
                    }
                }
                class Sample {
                    private final Logger log = null;
                    void t(Plain a, Excluded b, OnlyName c, IdOnly d) {
                        log.info("{}", a);
                        log.info("{}", b);
                        log.info("{}", c);
                        log.info("{}", d);
                    }
                }
                """);
        assertNoSensitiveLogProblems();
    }

    public void testQuickFixExcludesFieldFromToString() {
        this.myFixture.configureByText("Sample.java", """
                import org.slf4j.Logger;
                @interface Data { }
                @interface ToString {
                    boolean onlyExplicitlyIncluded() default false;
                    @interface Exclude { }
                    @interface Include { }
                }
                @Data
                class User {
                    String name;
                    String password;
                }
                class Sample {
                    private final Logger log = null;
                    void t(User user) {
                        log.info("{}", <error descr="Log statement writes 'user' whose toString() includes sensitive field 'password' (DSGVO/GDPR); exclude it from toString() or log an id">us<caret>er</error>);
                    }
                }
                """);
        this.myFixture.checkHighlighting(false, false, false, true);
        this.myFixture.launchAction(this.myFixture.findSingleIntention("Exclude 'password' from toString()"));
        String text = this.myFixture.getFile().getText();
        assertTrue("expected @ToString.Exclude on password, got: " + text,
                text.replaceAll("\\s+", " ").contains("@ToString.Exclude String password;"));
    }
}
