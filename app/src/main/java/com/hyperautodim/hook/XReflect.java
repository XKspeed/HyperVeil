package com.hyperautodim.hook;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 反射工具。所有方法 fail-soft：找不到就返回 null，由调用方决定降级策略，
 * 目的是让宿主版本漂移时只丢功能、不崩进程。
 */
final class XReflect {

    private XReflect() {
    }

    static Class<?> findClass(String name, ClassLoader cl) {
        try {
            return Class.forName(name, false, cl);
        } catch (Throwable t) {
            return null;
        }
    }

    static Method findMethodExact(Class<?> cls, String name, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        try {
            Method m = cls.getDeclaredMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    /** 按名称 + 参数个数查找（用于混淆名不稳定、但签名稳定的场景） */
    static Method findMethodByCount(Class<?> cls, String name, int paramCount, Class<?>... params) {
        if (cls == null) {
            return null;
        }
        Method exact = findMethodExact(cls, name, params);
        if (exact != null) {
            return exact;
        }
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == paramCount) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static Method findMethodAnyParamType(Class<?> cls, String name, Class<?> paramType) {
        if (cls == null) {
            return null;
        }
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != 1) {
                    continue;
                }
                if (m.getParameterTypes()[0] == paramType) {
                    m.setAccessible(true);
                    return m;
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static Object getStaticField(Class<?> cls, String name) {
        if (cls == null) {
            return null;
        }
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(null);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean hasMethod(Class<?> cls, String name) {
        if (cls == null) {
            return false;
        }
        try {
            for (Method m : cls.getDeclaredMethods()) {
                if (m.getName().equals(name)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
        }
        return false;
    }
}
