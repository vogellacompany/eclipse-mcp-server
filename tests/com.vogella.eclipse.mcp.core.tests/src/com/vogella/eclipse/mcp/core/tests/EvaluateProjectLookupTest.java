package com.vogella.eclipse.mcp.core.tests;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.List;

import org.eclipse.core.resources.IProject;
import org.eclipse.core.resources.ResourcesPlugin;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.jdt.core.IClasspathEntry;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.JavaCore;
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

	// the scan visits projects by name, so the dependent project comes before the owner
	private static final String DEPENDENT = "mcp-evaluate-lookup-0-dependent";

	private static final String OWNER = "mcp-evaluate-lookup-1-owner";

	private static final String BOX_SOURCE = """
			package lookup.sample;
			public class Box<K, V> {
				K key;
				V value;
				public static class Entry<T> {
					T item;
				}
			}
			""";

	private final TestFixture fixture = new TestFixture();

	@AfterEach
	void dispose() throws Exception {
		fixture.dispose();
	}

	@Test
	void findsTheProjectOfAGenericFrame() throws Exception {
		IJavaProject project = projectWithBox(PROJECT);

		assertNull(project.findType("lookup.sample.Box<K,V>"),
				"findType resolves a name with type parameters, so the lookup needs no cut");
		assertProject(PROJECT, EvaluateTool.projectDeclaring("lookup.sample.Box<K,V>"));
	}

	@Test
	void findsTheProjectOfAPlainFrame() throws Exception {
		projectWithBox(PROJECT);

		assertProject(PROJECT, EvaluateTool.projectDeclaring("lookup.sample.Box"));
	}

	@Test
	void findsTheProjectOfAGenericMemberFrame() throws Exception {
		projectWithBox(PROJECT);

		assertProject(PROJECT, EvaluateTool.projectDeclaring("lookup.sample.Box$Entry<T>"));
	}

	@Test
	void prefersTheDeclaringProjectOverOneThatOnlyDependsOnIt() throws Exception {
		IJavaProject owner = projectWithBox(OWNER);
		IJavaProject dependent = fixture.createJavaProject(DEPENDENT);
		IClasspathEntry[] entries = Arrays.copyOf(dependent.getRawClasspath(), dependent.getRawClasspath().length + 1);
		entries[entries.length - 1] = JavaCore.newProjectEntry(owner.getPath());
		dependent.setRawClasspath(entries, new NullProgressMonitor());

		List<String> order = Arrays.stream(ResourcesPlugin.getWorkspace().getRoot().getProjects())
				.map(IProject::getName).toList();
		assertTrue(order.indexOf(DEPENDENT) < order.indexOf(OWNER),
				"the scan must reach the dependent project first, or this test proves nothing: " + order);
		assertNotNull(dependent.findType("lookup.sample.Box"),
				"the dependent project must see the type through its classpath, or this test proves nothing");

		assertProject(OWNER, EvaluateTool.projectDeclaring("lookup.sample.Box<K,V>"));
	}

	@Test
	void answersNothingForATypeNoProjectDeclares() {
		assertNull(EvaluateTool.projectDeclaring("lookup.sample.Missing<T>"));
	}

	private IJavaProject projectWithBox(String name) throws Exception {
		IJavaProject project = fixture.createJavaProject(name);
		TestFixture.addType(project, "lookup.sample", "Box", BOX_SOURCE);
		return project;
	}

	private static void assertProject(String expected, IJavaProject found) {
		assertNotNull(found, "the frame's type must resolve to a project");
		assertEquals(expected, found.getElementName());
	}
}
