package com.condos.billing.security;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.security.access.prepost.PostAuthorize;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * S1-01: con @EnableMethodSecurity activo, una SpEL inválida en @PreAuthorize
 * produce 500 en runtime. Este test (sin levantar contexto ni Mongo) recorre
 * todos los @RestController del módulo y verifica que:
 *  1) cada expresión parsea con SpelExpressionParser;
 *  2) cada @jwtAuth.metodo(...) existe en JwtAuth con esa aridad;
 *  3) cada #variable referenciada es un parámetro del método (requiere -parameters).
 */
class PreAuthorizeExpressionsTest {

    private static final Pattern BEAN_CALL = Pattern.compile("@jwtAuth\\.(\\w+)\\(");
    private static final Pattern VAR = Pattern.compile("#(\\w+)");

    @Test
    void allSecurityExpressionsAreValid() throws Exception {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        var parser = new SpelExpressionParser();
        List<String> problems = new ArrayList<>();
        int checked = 0;

        for (BeanDefinition bd : scanner.findCandidateComponents("com.condos.billing")) {
            Class<?> type = Class.forName(bd.getBeanClassName());
            for (Method m : type.getDeclaredMethods()) {
                List<String> exprs = new ArrayList<>();
                PreAuthorize pre = m.getAnnotation(PreAuthorize.class);
                if (pre != null) exprs.add(pre.value());
                PostAuthorize post = m.getAnnotation(PostAuthorize.class);
                if (post != null) exprs.add(post.value());

                Set<String> params = Arrays.stream(m.getParameters())
                        .map(Parameter::getName).collect(Collectors.toSet());
                String where = type.getSimpleName() + "#" + m.getName();

                for (String expr : exprs) {
                    checked++;
                    try {
                        parser.parseExpression(expr);
                    } catch (Exception e) {
                        problems.add(where + ": SpEL no parsea: " + e.getMessage());
                    }
                    Matcher bm = BEAN_CALL.matcher(expr);
                    while (bm.find()) {
                        int arity = countArgs(expr, bm.end());
                        String name = bm.group(1);
                        boolean exists = Arrays.stream(JwtAuth.class.getMethods())
                                .anyMatch(jm -> jm.getName().equals(name) && jm.getParameterCount() == arity);
                        if (!exists) problems.add(where + ": JwtAuth." + name + "/" + arity + " no existe");
                    }
                    Matcher vm = VAR.matcher(expr);
                    while (vm.find()) {
                        if (!params.contains(vm.group(1))) {
                            problems.add(where + ": #" + vm.group(1) + " no es parámetro " + params);
                        }
                    }
                    if (expr.contains("authentication.details")) {
                        problems.add(where + ": usa authentication.details (formato legado)");
                    }
                }
            }
        }
        assertThat(checked).as("se revisó al menos una expresión").isPositive();
        assertThat(problems).isEmpty();
    }

    /** Cuenta argumentos de nivel superior desde la posición posterior al '('. */
    private static int countArgs(String s, int start) {
        int depth = 1, args = 0;
        boolean any = false;
        for (int i = start; i < s.length() && depth > 0; i++) {
            char c = s.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if (c == ')' || c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 1) args++;
            if (depth > 0 && !Character.isWhitespace(c)) any = true;
        }
        return any ? args + 1 : 0;
    }
}
