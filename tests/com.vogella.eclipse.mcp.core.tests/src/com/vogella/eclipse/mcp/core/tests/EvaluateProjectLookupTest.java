package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import org.eclipse.jdt.core.IJavaProject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import com.vogella.eclipse.mcp.debug.internal.EvaluateTool;

/**
 * The project eclipse_debug_evaluate compiles against when the launch names none: the one
 * that declares the frame's type, whose name the debug model gives with type parameters
 * for a generic class.
 */
class EvaluateProjectLookupTest {

	private static final String PROJECT = "mcp-evaluate-lookup";

	private static final String BOX_SOURCE = """
			package lookup.sample;
			public class Box<K, V> {
				K key;
				V value;
			}
			""";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void dispose() throws Exception {
		fixture.dispose();
	}

	@Test
	void findsTheProjectOfAGenericFrame() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "lookup.sample", "Box", BOX_SOURCE);

		assertNull(project.findType("lookup.sample.Box<K,V>"),
				"findType resolves a name with type parameters, so the lookup needs no cut");
		IJavaProject found = EvaluateTool.projectDeclaring("lookup.sample.Box<K,V>");
		assertNotNull(found, "a generic frame's type must resolve to its project");
		assertEquals(PROJECT, found.getElementName());
	}

	@Test
	void findsTheProjectOfAPlainFrame() throws Exception {
		IJavaProject project = fixture.createJavaProject(PROJECT);
		TestFixture.addType(project, "lookup.sample", "Box", BOX_SOURCE);

		IJavaProject found = EvaluateTool.projectDeclaring("lookup.sample.Box");
		assertNotNull(found);
		assertEquals(PROJECT, found.getElementName());
	}

	@Test
	void answersNothingForATypeNoProjectDeclares() {
		assertNull(EvaluateTool.projectDeclaring("lookup.sample.Missing<T>"));
	}
}
