package com.dslplatform.json.runtime;

import com.dslplatform.json.ConfigurationException;
import com.dslplatform.json.Nullable;

import java.lang.invoke.LambdaMetafactory;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Type;

abstract class Reflection {

	static final class ReadField implements Settings.Function {
		private final Field field;

		ReadField(Field field) {
			this.field = field;
		}

		@Override
		public Object apply(@Nullable Object instance) {
			try {
				return field.get(instance);
			} catch (IllegalArgumentException e){
				throw new ConfigurationException("Unable to find field " + field.getName() + " in " + field.getDeclaringClass() + " for object " + instance, e);
			} catch (IllegalAccessException e) {
				throw new ConfigurationException("Unable to read field " + field.getName() + " of " + field.getDeclaringClass(), e);
			}
		}
	}

	static final class ReadMethod implements Settings.Function {
		private final Method method;
		private int threshold;
		private int calls;
		@Nullable
		private Settings.Function getter;

		/**
		 * @deprecated will be removed; use {@link #ReadMethod(Method, int)}.
		 */
		@Deprecated
		ReadMethod(Method method) {
			this(method, -1);
		}

		ReadMethod(Method method, int lambdaAccessor) {
			this.method = method;
			if (lambdaAccessor == 0) {
				this.getter = generate(method);
				this.threshold = -1;
			} else {
				this.threshold = lambdaAccessor;
			}
		}

		@Override
		public Object apply(@Nullable Object instance) {
			Settings.Function getter = this.getter;
			if (getter == null && threshold > 0 && ++calls == threshold) {
				getter = generate(method);
				if (getter != null) this.getter = getter;
				else threshold = -1;
			}
			try {
				return getter == null ? method.invoke(instance) : getter.apply(instance);
			} catch (Error ex) {
				throw ex;
			} catch (Throwable ex) {
				throw new ConfigurationException("Unable to call method " + method.getName() + " of " + method.getDeclaringClass(), unwrap(ex));
			}
		}

		@Nullable
		private static Settings.Function generate(final Method method) {
			try {
				MethodHandles.Lookup lookup = MethodHandles.lookup();
				MethodHandle target = lookup.unreflect(method);
				MethodType type = target.type();
				return (Settings.Function) LambdaMetafactory.metafactory(
						lookup,
						"apply",
						MethodType.methodType(Settings.Function.class),
						MethodType.methodType(Object.class, Object.class),
						target,
						MethodType.methodType(boxed(type.returnType()), type.parameterType(0))).getTarget().invoke();
			} catch (Throwable ignore) {
				// access may be denied or java.lang.invoke missing; Method.invoke is always correct
				return null;
			}
		}
	}

	static final class SetField implements Settings.BiConsumer {
		private final Field field;

		SetField(Field field) {
			this.field = field;
		}

		@Override
		public void accept(Object instance, @Nullable Object value) {
			try {
				field.set(instance, value);
			} catch (IllegalArgumentException e){
				throw new ConfigurationException("Unable to set field " + field.getName() + " in " + field.getDeclaringClass() + " of object " + instance + " to value of type " + (value == null ? "Void" : value.getClass().getCanonicalName()), e);
			} catch (IllegalAccessException e) {
				throw new ConfigurationException("Unable to set field " + field.getName() + " of " + field.getDeclaringClass(), e);
			}
		}
	}

	static final class SetMethod implements Settings.BiConsumer {
		private final Method method;
		private int threshold;
		private int calls;
		@Nullable
		private Settings.BiConsumer setter;

		/**
		 * @deprecated will be removed; use {@link #SetMethod(Method, int)}.
		 */
		@Deprecated
		SetMethod(Method method) {
			this(method, -1);
		}

		SetMethod(Method method, int lambdaAccessor) {
			this.method = method;
			if (lambdaAccessor == 0) {
				this.setter = generate(method);
				this.threshold = -1;
			} else {
				this.threshold = lambdaAccessor;
			}
		}

		@Override
		public void accept(Object instance, @Nullable Object value) {
			Settings.BiConsumer setter = this.setter;
			if (setter == null && threshold > 0 && ++calls == threshold) {
				setter = generate(method);
				if (setter != null) this.setter = setter;
				else threshold = -1;
			}
			try {
				if (setter == null) method.invoke(instance, value);
				else setter.accept(instance, value);
			} catch (Error ex) {
				throw ex;
			} catch (Throwable ex) {
				throw new ConfigurationException("Unable to call method " + method.getName() + " of " + method.getDeclaringClass(), unwrap(ex));
			}
		}

		@Nullable
		private static Settings.BiConsumer generate(final Method method) {
			try {
				MethodHandles.Lookup lookup = MethodHandles.lookup();
				MethodHandle target = lookup.unreflect(method);
				MethodType type = target.type();
				return (Settings.BiConsumer) LambdaMetafactory.metafactory(
						lookup,
						"accept",
						MethodType.methodType(Settings.BiConsumer.class),
						MethodType.methodType(void.class, Object.class, Object.class),
						target,
						MethodType.methodType(void.class, type.parameterType(0), boxed(type.parameterType(1)))).getTarget().invoke();
			} catch (Throwable ignore) {
				// access may be denied or java.lang.invoke missing; Method.invoke is always correct
				return null;
			}
		}
	}

	private static Throwable unwrap(final Throwable ex) {
		if (ex instanceof InvocationTargetException && ex.getCause() != null) return ex.getCause();
		return ex;
	}

	private static Class<?> boxed(final Class<?> type) {
		if (type == int.class) return Integer.class;
		if (type == long.class) return Long.class;
		if (type == boolean.class) return Boolean.class;
		if (type == double.class) return Double.class;
		if (type == float.class) return Float.class;
		if (type == short.class) return Short.class;
		if (type == byte.class) return Byte.class;
		if (type == char.class) return Character.class;
		return type;
	}

	private static boolean canUseTypeName = true;

	static String typeDescription(Type manifest) {
		if (manifest instanceof Class<?>) {
			return ((Class<?>)manifest).getName();
		} else if (canUseTypeName) {
			try {
				return tryTypeName(manifest);
			} catch (NoSuchMethodError ignore) {
				canUseTypeName = false;
			}
		}
		return manifest.toString();
	}

	private static String tryTypeName(Type manifest) {
		return manifest.getTypeName();
	}
}
