package com.dslplatform.json.models;

import com.dslplatform.json.CompiledJson;

/**
 * Plain model: renamed only through the dsljson.naming processor option, so the class level
 * annotation carries no namingStrategy.
 */
@CompiledJson
public class GloballyNamed {
	public int myValue;
	public String otherName;
}
