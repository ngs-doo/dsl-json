package com.dslplatform.json.processor;

import com.dslplatform.json.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Immutable description of a single property for {@link NamingStrategy}.
 * <p>
 * One instance per property of the class being processed, in declaration order, each carrying
 * the {@code ownerName} of the class it belongs to — which is how per-class or per-package
 * naming exceptions are expressed without touching every model.
 * <p>
 * Instances are handed to the strategy by the framework and are only meaningful as identity
 * keys of the map returned from {@link NamingStrategy#prepareNames(List)}: two views are equal
 * when they describe the same property of the same class.
 *
 * @see MinifiedNaming
 */
public final class PropertyInfo {

	private final String ownerName;
	private final String id;
	private final String name;
	@Nullable
	private final String alias;
	private final List<String> alternativeNames;
	private final int index;
	private final boolean mandatory;
	private final String typeName;

	public PropertyInfo(
			final String ownerName,
			final String id,
			final String name,
			@Nullable final String alias,
			final List<String> alternativeNames,
			final int index,
			final boolean mandatory,
			final String typeName) {
		this.ownerName = ownerName;
		this.id = id;
		this.name = name;
		this.alias = alias;
		this.alternativeNames = Collections.unmodifiableList(new ArrayList<String>(alternativeNames));
		this.index = index;
		this.mandatory = mandatory;
		this.typeName = typeName;
	}

	/**
	 * Creates a property view for a processor attribute.
	 *
	 * @param attribute analyzed property
	 * @param ownerName binary name of the class the property belongs to
	 * @return property view
	 */
	public static PropertyInfo of(final AttributeInfo attribute, final String ownerName) {
		return new PropertyInfo(
				ownerName,
				attribute.id,
				attribute.name,
				attribute.alias,
				attribute.alternativeNames,
				attribute.index,
				attribute.mandatory,
				attribute.typeName);
	}

	/**
	 * Binary name of the class this property belongs to, eg: {@code com.acme.Order} or
	 * {@code com.acme.Order$Item} for a nested class — the same representation as
	 * {@code Class.getName()}, so one strategy works for the Java processor and the Scala
	 * generator alike.
	 */
	public String ownerName() {
		return ownerName;
	}

	/** Name the property would use without a strategy: the explicit alias, else the Java name. */
	public String id() {
		return id;
	}

	/** Java name of the property (field or bean property). */
	public String name() {
		return name;
	}

	/**
	 * Explicit wire name from {@code @JsonAttribute(name = ...)} or an external alias, or null.
	 * Explicit names already win over a strategy — the built-ins leave them untouched.
	 */
	@Nullable
	public String alias() {
		return alias;
	}

	/** Names also accepted while reading. Never renamed, so old payloads stay readable. */
	public List<String> alternativeNames() {
		return alternativeNames;
	}

	/** {@code @JsonAttribute(index = ...)}, or -1 when not defined. */
	public int index() {
		return index;
	}

	/** Whether the property must exist in incoming JSON. */
	public boolean mandatory() {
		return mandatory;
	}

	/** Declared type as a type signature, eg: {@code java.util.List<com.acme.Item>}. */
	public String typeName() {
		return typeName;
	}

	@Override
	public boolean equals(@Nullable final Object other) {
		if (this == other) return true;
		if (!(other instanceof PropertyInfo)) return false;
		final PropertyInfo property = (PropertyInfo) other;
		return ownerName.equals(property.ownerName) && id.equals(property.id);
	}

	@Override
	public int hashCode() {
		return 31 * ownerName.hashCode() + id.hashCode();
	}

	@Override
	public String toString() {
		return ownerName + "." + id;
	}
}
