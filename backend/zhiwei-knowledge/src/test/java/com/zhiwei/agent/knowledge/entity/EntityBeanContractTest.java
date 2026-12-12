package com.zhiwei.agent.knowledge.entity;

import org.apache.ibatis.reflection.Reflector;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;

import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 实体上的领域方法不能破坏 JavaBeans 约定。
 * <p>
 * 实体里加 {@code isXxx()} 这类行为方法时，如果和某个字段同名（如字段 escalated + 方法 isEscalated()），
 * MyBatis 会认为该属性有两个类型不同的 getter，插入 / 查询时直接抛异常——编译和普通单测都发现不了。
 * 这里用 MyBatis 自己的 Reflector 把每个字段读一遍，提前暴露这类冲突。
 */
class EntityBeanContractTest {

    @ParameterizedTest
    @ValueSource(classes = {KbDocument.class, KbRevisionTask.class, KbGapQuestion.class, KnowledgeBase.class})
    void everyPersistentFieldHasExactlyOneGetter(Class<?> type) throws Exception {
        Reflector reflector = new Reflector(type);
        Object instance = type.getDeclaredConstructor().newInstance();
        for (Class<?> current = type; current != Object.class; current = current.getSuperclass()) {
            for (Field field : current.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                String property = field.getName();
                assertThatCode(() -> reflector.getGetInvoker(property).invoke(instance, null))
                        .as("%s.%s", type.getSimpleName(), property)
                        .doesNotThrowAnyException();
            }
        }
    }
}
