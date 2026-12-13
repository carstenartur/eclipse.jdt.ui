/*******************************************************************************
 * Copyright (c) 2026 Carsten Hammer and others.
 *
 * This program and the accompanying materials
 * are made available under the terms of the Eclipse Public License 2.0
 * which accompanies this distribution, and is available at
 * https://www.eclipse.org/legal/epl-2.0/
 *
 * SPDX-License-Identifier: EPL-2.0
 *******************************************************************************/
package org.eclipse.jdt.ui.tests.quickfix;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.ToIntFunction;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;

import org.eclipse.jdt.testplugin.JavaProjectHelper;

import org.eclipse.core.runtime.CoreException;
import org.eclipse.core.runtime.IProgressMonitor;
import org.eclipse.core.runtime.IStatus;
import org.eclipse.core.runtime.NullProgressMonitor;
import org.eclipse.core.runtime.OperationCanceledException;
import org.eclipse.core.runtime.Status;

import org.eclipse.text.edits.InsertEdit;
import org.eclipse.text.edits.MultiTextEdit;
import org.eclipse.text.edits.TextEditGroup;

import org.eclipse.ltk.core.refactoring.CategorizedTextEditGroup;
import org.eclipse.ltk.core.refactoring.Change;
import org.eclipse.ltk.core.refactoring.CompositeChange;
import org.eclipse.ltk.core.refactoring.GroupCategory;
import org.eclipse.ltk.core.refactoring.GroupCategorySet;
import org.eclipse.ltk.core.refactoring.RefactoringStatus;
import org.eclipse.ltk.core.refactoring.TextEditBasedChange;
import org.eclipse.ltk.core.refactoring.TextEditBasedChangeGroup;

import org.eclipse.jdt.core.ICompilationUnit;
import org.eclipse.jdt.core.IJavaProject;
import org.eclipse.jdt.core.IPackageFragment;
import org.eclipse.jdt.core.IPackageFragmentRoot;
import org.eclipse.jdt.core.refactoring.CompilationUnitChange;

import org.eclipse.jdt.internal.corext.fix.CleanUpRefactoring;
import org.eclipse.jdt.internal.corext.fix.CoordinatedCleanUpChange;
import org.eclipse.jdt.internal.corext.fix.TextEditFix;

import org.eclipse.jdt.ui.cleanup.CleanUpContext;
import org.eclipse.jdt.ui.cleanup.ICleanUpFix;
import org.eclipse.jdt.ui.tests.core.rules.ProjectTestSetup;

import org.eclipse.jdt.internal.ui.fix.AbstractCleanUp;

/** Tests atomic presentation and execution of coordinated cleanup candidates. */
public class CoordinatedCleanUpPreviewTest extends QuickFixTest {

	@Rule
	public ProjectTestSetup projectSetup= new ProjectTestSetup();

	private IJavaProject fProject;
	private IPackageFragmentRoot fSourceFolder;

	@Before
	public void setUp() throws Exception {
		fProject= projectSetup.getProject();
		fSourceFolder= JavaProjectHelper.addSourceContainer(fProject, "src"); //$NON-NLS-1$
	}

	@After
	public void tearDown() throws Exception {
		JavaProjectHelper.clear(fProject, projectSetup.getDefaultClasspath());
	}

	@Test
	public void testCoordinatedFilesBecomeOneNodeWhileIndependentFileRemainsSelectable() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		IndependentFileCleanUp independent= new IndependentFileCleanUp(fixture.independent());

		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first(), fixture.independent()),
				coordinated, independent);
		RefactoringStatus status= refactoring.checkAllConditions(new NullProgressMonitor());
		assertFalse(status.toString(), status.hasError());

		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		assertEquals(2, root.getChildren().length);

		CoordinatedCleanUpChange atomic= findCoordinated(root);
		assertEquals(List.of("candidate-a"), atomic.getCandidateIds()); //$NON-NLS-1$
		assertEquals(Set.of(fixture.first(), fixture.second()), Set.copyOf(atomic.getCompilationUnits()));
		assertEquals(2, atomic.getChanges().length);
		assertEquals("Convert the coordinated API", atomic.getName()); //$NON-NLS-1$
		assertTrue(atomic.getDescription().contains("all affected source files")); //$NON-NLS-1$

		Change independentChange= findIndependent(root);
		assertTrue(independentChange instanceof TextEditBasedChange);
		assertEquals(fixture.independent(), independentChange.getAdapter(ICompilationUnit.class));

		atomic.setEnabled(false);
		for (Change child : atomic.getChanges()) {
			assertFalse(child.isEnabled());
		}
		assertTrue(independentChange.isEnabled());

		atomic.setEnabled(true);
		for (Change child : atomic.getChanges()) {
			assertTrue(child.isEnabled());
		}
	}

	@Test
	public void testPartialNestedSelectionFailsClosedBeforeResourceModification() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), coordinated);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CoordinatedCleanUpChange atomic= findCoordinated((CompositeChange) refactoring.createChange(null));
		atomic.initializeValidationData(new NullProgressMonitor());
		atomic.getChanges()[0].setEnabled(false);

		RefactoringStatus validity= atomic.isValid(new NullProgressMonitor());
		assertTrue(validity.toString(), validity.hasFatalError());
		try {
			atomic.perform(new NullProgressMonitor());
			fail("A partially selected coordinated cleanup must not be performed"); //$NON-NLS-1$
		} catch (CoreException expected) {
			assertTrue(expected.getStatus().getMessage().contains("atomic unit")); //$NON-NLS-1$
		} finally {
			atomic.dispose();
		}

		assertEquals(fixture.firstSource(), fixture.first().getSource());
		assertEquals(fixture.secondSource(), fixture.second().getSource());
	}

	@Test
	public void testPartialTextEditGroupSelectionFailsClosedAndWholeCandidateRestoresGroups() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), coordinated);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		CoordinatedCleanUpChange atomic= findCoordinated(root);
		try {
			atomic.initializeValidationData(new NullProgressMonitor());
			assertFalse(atomic.isValid(new NullProgressMonitor()).hasError());
			assertEquals(2, atomic.getChanges().length);
			for (Change child : atomic.getChanges()) {
				assertTrue(child instanceof CompilationUnitChange);
				TextEditBasedChangeGroup[] groups= ((CompilationUnitChange) child).getChangeGroups();
				assertEquals(1, groups.length);
				assertEquals(1, groups[0].getTextEdits().length);
				assertTrue(groups[0].isEnabled());
			}
			CompilationUnitChange firstChange= (CompilationUnitChange) atomic.getChanges()[0];
			assertEquals(fixture.first(), firstChange.getAdapter(ICompilationUnit.class));
			TextEditBasedChangeGroup disabledGroup= firstChange.getChangeGroups()[0];
			disabledGroup.setEnabled(false);
			assertTrue(atomic.isEnabled());
			assertTrue(firstChange.isEnabled());
			assertFalse(disabledGroup.isEnabled());
			assertTrue(((CompilationUnitChange) atomic.getChanges()[1]).getChangeGroups()[0].isEnabled());
			assertEquals(fixture.firstSource(), firstChange.getPreviewContent(new NullProgressMonitor()));

			RefactoringStatus validity= atomic.isValid(new NullProgressMonitor());
			assertTrue(validity.toString(), validity.hasFatalError());
			try {
				atomic.perform(new NullProgressMonitor());
				fail("A coordinated cleanup with a disabled text edit group must not be performed"); //$NON-NLS-1$
			} catch (CoreException expected) {
				assertTrue(expected.getStatus().getMessage().contains("atomic unit")); //$NON-NLS-1$
			}
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());

			atomic.setEnabled(false);
			assertFalse(atomic.isEnabled());
			assertFalse(atomic.isValid(new NullProgressMonitor()).hasError());
			for (Change child : atomic.getChanges()) {
				assertFalse(child.isEnabled());
				for (TextEditBasedChangeGroup group : ((CompilationUnitChange) child).getChangeGroups()) {
					assertFalse(group.isEnabled());
				}
			}

			atomic.setEnabled(true);
			assertTrue(atomic.isEnabled());
			for (Change child : atomic.getChanges()) {
				assertTrue(child.isEnabled());
				for (TextEditBasedChangeGroup group : ((CompilationUnitChange) child).getChangeGroups()) {
					assertTrue(group.isEnabled());
				}
			}
			assertFalse(atomic.isValid(new NullProgressMonitor()).hasError());
			assertEquals("// coordinated\n" + fixture.firstSource(), firstChange.getPreviewContent(new NullProgressMonitor())); //$NON-NLS-1$
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());
		} finally {
			root.dispose();
		}
	}

	@Test
	public void testDisabledEmptyTextEditGroupsKeepCompleteCandidateValid() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		AbstractCleanUp emptyGroupCleanUp= new AbstractCleanUp() {
			@Override
			public ICleanUpFix createFix(CleanUpContext context) throws CoreException {
				ICompilationUnit unit= context.getCompilationUnit();
				// TextEditFix also supplies the empty metadata groups used by import fixes.
				return new TextEditFix(new InsertEdit(unit.getSource().length(), "// metadata\n"), //$NON-NLS-1$
						unit, "Empty metadata group"); //$NON-NLS-1$
			}
		};
		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), coordinated, emptyGroupCleanUp);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		Change undo= null;
		try {
			CoordinatedCleanUpChange atomic= findCoordinated(root);
			root.initializeValidationData(new NullProgressMonitor());
			Map<ICompilationUnit, String> expected= Map.of(
					fixture.first(), "// coordinated\n" + fixture.firstSource() + "// metadata\n", //$NON-NLS-1$ //$NON-NLS-2$
					fixture.second(), "// coordinated\n" + fixture.secondSource() + "// metadata\n"); //$NON-NLS-1$ //$NON-NLS-2$
			assertEquals(2, atomic.getChanges().length);
			for (Change child : atomic.getChanges()) {
				CompilationUnitChange fileChange= (CompilationUnitChange) child;
				TextEditBasedChangeGroup[] groups= fileChange.getChangeGroups();
				assertEquals(2, groups.length);
				int emptyGroups= 0;
				for (TextEditBasedChangeGroup group : groups) {
					if (group.getTextEditGroup().isEmpty()) {
						emptyGroups++;
						group.setEnabled(false);
					} else {
						assertTrue(group.isEnabled());
					}
				}
				assertEquals(1, emptyGroups);
				assertTrue(fileChange.isEnabled());
				assertEquals(expected.get(fileChange.getAdapter(ICompilationUnit.class)),
						fileChange.getPreviewContent(new NullProgressMonitor()));
				for (TextEditBasedChangeGroup group : groups) {
					assertEquals(!group.getTextEditGroup().isEmpty(), group.isEnabled());
				}
			}
			assertTrue(atomic.isEnabled());
			assertFalse(atomic.isValid(new NullProgressMonitor()).hasError());
			assertFalse(root.isValid(new NullProgressMonitor()).hasError());
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());

			undo= root.perform(new NullProgressMonitor());
			assertNotNull(undo);
			assertEquals(expected.get(fixture.first()), fixture.first().getSource());
			assertEquals(expected.get(fixture.second()), fixture.second().getSource());
			undo.initializeValidationData(new NullProgressMonitor());
			assertFalse(undo.isValid(new NullProgressMonitor()).hasError());
			Change redo= undo.perform(new NullProgressMonitor());
			if (redo != null) {
				redo.dispose();
			}
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());
		} finally {
			if (undo != null) {
				undo.dispose();
			}
			root.dispose();
		}
	}

	@Test
	public void testAtomicApplyAndUndoRestoresEveryFile() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), coordinated);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CoordinatedCleanUpChange atomic= findCoordinated((CompositeChange) refactoring.createChange(null));
		atomic.initializeValidationData(new NullProgressMonitor());
		assertFalse(atomic.isValid(new NullProgressMonitor()).hasError());

		Change undo= atomic.perform(new NullProgressMonitor());
		assertNotNull(undo);
		assertEquals("// coordinated\n" + fixture.firstSource(), fixture.first().getSource()); //$NON-NLS-1$
		assertEquals("// coordinated\n" + fixture.secondSource(), fixture.second().getSource()); //$NON-NLS-1$

		undo.initializeValidationData(new NullProgressMonitor());
		assertFalse(undo.isValid(new NullProgressMonitor()).hasError());
		undo.perform(new NullProgressMonitor());
		undo.dispose();

		assertEquals(fixture.firstSource(), fixture.first().getSource());
		assertEquals(fixture.secondSource(), fixture.second().getSource());
	}

	@Test
	public void testFailedFirstCandidateRetainsPartialUndoAndOpaquePreview() throws Exception {
		RecoveryFixture recovery= createRecoveryFixture(false, true, Failure.CORE);
		// A shallow delegate flag must not disable an otherwise enabled candidate.
		recovery.delegate().setEnabledShallow(false);
		try {
			try {
				recovery.root().perform(new NullProgressMonitor());
				fail("The second file must fail after the first file was changed"); //$NON-NLS-1$
			} catch (CoreException expected) {
				assertTrue(expected.getStatus().getMessage().contains("Injected failure")); //$NON-NLS-1$
			}
			assertEquals(List.of("first", "second"), recovery.events()); //$NON-NLS-1$ //$NON-NLS-2$
			assertEquals("// coordinated\n" + recovery.source().firstSource(), recovery.source().first().getSource()); //$NON-NLS-1$
			assertEquals(recovery.source().secondSource(), recovery.source().second().getSource());
			assertOpaqueFailedCandidate(recovery);
			assertFalse(recovery.delegate().isEnabled());
			assertEquals(1, recovery.first().disposeCount);
			assertEquals(0, recovery.failing().disposeCount);

			performRecovery(recovery.root());
			assertEquals(List.of("first", "second", "undo:first"), recovery.events()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			assertEquals(recovery.source().firstSource(), recovery.source().first().getSource());
			assertEquals(recovery.source().secondSource(), recovery.source().second().getSource());
		} finally {
			disposeRecovery(recovery);
		}
		assertEquals(1, recovery.first().disposeCount);
		assertEquals(1, recovery.failing().disposeCount);
	}

	@Test
	public void testCanceledCandidateRestoresPartialUndoBeforeEarlierOrdinaryChange() throws Exception {
		RecoveryFixture recovery= createRecoveryFixture(true, true, Failure.CANCEL);
		try {
			try {
				recovery.root().perform(new NullProgressMonitor());
				fail("The second file must cancel after the earlier changes were performed"); //$NON-NLS-1$
			} catch (OperationCanceledException expected) {
				assertTrue(expected.getMessage().contains("Injected cancellation")); //$NON-NLS-1$
			}
			assertEquals(List.of("ordinary", "first", "second"), recovery.events()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			assertEquals("// independent\n" + recovery.ordinarySource(), recovery.source().independent().getSource()); //$NON-NLS-1$
			assertEquals("// coordinated\n" + recovery.source().firstSource(), recovery.source().first().getSource()); //$NON-NLS-1$
			assertEquals(recovery.source().secondSource(), recovery.source().second().getSource());
			assertOpaqueFailedCandidate(recovery);

			performRecovery(recovery.root());
			assertEquals(List.of("ordinary", "first", "second", "undo:first", "undo:ordinary"), recovery.events()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$ //$NON-NLS-4$ //$NON-NLS-5$
			assertEquals(recovery.ordinarySource(), recovery.source().independent().getSource());
			assertEquals(recovery.source().firstSource(), recovery.source().first().getSource());
			assertEquals(recovery.source().secondSource(), recovery.source().second().getSource());
			assertEquals(1, recovery.ordinary().disposeCount);
			assertEquals(1, recovery.first().disposeCount);
			assertEquals(0, recovery.failing().disposeCount);
		} finally {
			disposeRecovery(recovery);
		}
		assertEquals(1, recovery.ordinary().disposeCount);
		assertEquals(1, recovery.first().disposeCount);
		assertEquals(1, recovery.failing().disposeCount);
	}

	@Test
	public void testEarlierChangeWithoutUndoStillSuppressesRootRecovery() throws Exception {
		RecoveryFixture recovery= createRecoveryFixture(true, false, Failure.CORE);
		try {
			try {
				recovery.root().perform(new NullProgressMonitor());
				fail("The second coordinated file must fail"); //$NON-NLS-1$
			} catch (CoreException expected) {
				assertTrue(expected.getStatus().getMessage().contains("Injected failure")); //$NON-NLS-1$
			}
			assertEquals(List.of("ordinary", "first", "second"), recovery.events()); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
			assertNotNull(recovery.delegate().getUndoUntilException());
			assertNull("An earlier change without Undo must still suppress whole-root recovery", //$NON-NLS-1$
					recovery.root().getUndoUntilException());
			assertEquals("// independent\n" + recovery.ordinarySource(), recovery.source().independent().getSource()); //$NON-NLS-1$
			assertEquals("// coordinated\n" + recovery.source().firstSource(), recovery.source().first().getSource()); //$NON-NLS-1$
			assertEquals(recovery.source().secondSource(), recovery.source().second().getSource());
			assertOpaqueFailedCandidate(recovery);
		} finally {
			disposeRecovery(recovery);
		}
		assertEquals(1, recovery.ordinary().disposeCount);
		assertEquals(1, recovery.first().disposeCount);
		assertEquals(1, recovery.failing().disposeCount);
	}

	@Test
	public void testAllCandidateGuardsRunBeforeGraphFlagsOrSourcesChange() throws Exception {
		Fixture fixture= createFixture();
		String independentSource= fixture.independent().getSource();
		DisjointCoordinatedCleanUp coordinated= new DisjointCoordinatedCleanUp(
				new Candidate("candidate-a", "First migration", fixture.first(), "// first\n"), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				new Candidate("candidate-b", "Second migration", fixture.second(), "// second\n")); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first(), fixture.independent()),
				coordinated, new IndependentFileCleanUp(fixture.independent()));
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());
		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		List<CoordinatedCleanUpChange> candidates= java.util.Arrays.stream(root.getChildren())
				.filter(CoordinatedCleanUpChange.class::isInstance)
				.map(CoordinatedCleanUpChange.class::cast).toList();
		assertEquals(2, candidates.size());
		CoordinatedCleanUpChange first= candidates.get(0);
		CoordinatedCleanUpChange second= candidates.get(1);
		assertEquals(List.of("candidate-a"), first.getCandidateIds()); //$NON-NLS-1$
		assertEquals(List.of("candidate-b"), second.getCandidateIds()); //$NON-NLS-1$
		CompositeChange firstDelegate= (CompositeChange) first.getChanges()[0].getParent();
		CompositeChange secondDelegate= (CompositeChange) second.getChanges()[0].getParent();
		Change independent= findIndependent(root);
		List<String> events= new ArrayList<>();
		RecordingChange ordinary= new RecordingChange(independent, "ordinary", events, Failure.NONE, true); //$NON-NLS-1$
		for (Change child : root.getChildren()) {
			assertTrue(root.remove(child));
		}
		Change[] originalChildren= { ordinary, first, second };
		root.addAll(originalChildren);
		root.initializeValidationData(new NullProgressMonitor());
		assertFalse(root.isValid(new NullProgressMonitor()).hasError());
		firstDelegate.setEnabledShallow(false);
		second.getChanges()[0].setEnabled(false);
		try {
			try {
				root.perform(new NullProgressMonitor());
				fail("The later partial candidate must prevent all earlier execution"); //$NON-NLS-1$
			} catch (CoreException expected) {
				assertTrue(expected.getStatus().getMessage().contains("atomic unit")); //$NON-NLS-1$
			}
			assertArrayEquals(originalChildren, root.getChildren());
			for (Change child : root.getChildren()) {
				assertSame(root, child.getParent());
			}
			assertNull(firstDelegate.getParent());
			assertNull(secondDelegate.getParent());
			assertFalse(firstDelegate.isEnabled());
			assertTrue(first.isEnabled());
			assertTrue(first.getChanges()[0].isEnabled());
			assertTrue(second.isEnabled());
			assertFalse(second.getChanges()[0].isEnabled());
			assertTrue(events.toString(), events.isEmpty());
			assertEquals(0, ordinary.disposeCount);
			assertNull(root.getUndoUntilException());
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());
			assertEquals(independentSource, fixture.independent().getSource());
		} finally {
			Change undo= root.getUndoUntilException();
			if (undo != null) {
				undo.dispose();
			}
			root.dispose();
		}
		assertEquals(1, ordinary.disposeCount);
	}

	@Test
	public void testDisjointCandidatesFromOneCleanupRemainIndependentlySelectable() throws Exception {
		Fixture fixture= createFixture();
		DisjointCoordinatedCleanUp cleanUp= new DisjointCoordinatedCleanUp(
				new Candidate("candidate-b", "Second migration", fixture.second(), "// second\n"), //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$
				new Candidate("candidate-a", "First migration", fixture.first(), "// first\n")); //$NON-NLS-1$ //$NON-NLS-2$ //$NON-NLS-3$

		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.second()), cleanUp);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		assertEquals(2, root.getChildren().length);

		CoordinatedCleanUpChange first= (CoordinatedCleanUpChange)root.getChildren()[0];
		CoordinatedCleanUpChange second= (CoordinatedCleanUpChange)root.getChildren()[1];
		assertEquals(List.of("candidate-a"), first.getCandidateIds()); //$NON-NLS-1$
		assertEquals(List.of("candidate-b"), second.getCandidateIds()); //$NON-NLS-1$
		first.setEnabled(false);
		assertFalse(first.isEnabled());
		assertTrue(second.isEnabled());
	}

	@Test
	public void testCoordinatedFilesFollowPreviewOrderRatherThanChangeOrder() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.second(), fixture.first()); //$NON-NLS-1$ //$NON-NLS-2$

		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), coordinated);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CoordinatedCleanUpChange atomic= findCoordinated((CompositeChange) refactoring.createChange(null));
		assertEquals(List.of(fixture.second(), fixture.first()), atomic.getCompilationUnits());
		assertEquals(List.of(fixture.second(), fixture.first()),
				java.util.Arrays.stream(atomic.getChanges())
						.map(change -> change.getAdapter(ICompilationUnit.class))
						.toList());
	}

	@Test
	public void testOverlappingCandidatesAreMergedIntoOneSafeSelectionUnit() throws Exception {
		Fixture fixture= createFixture();
		CoordinatedScopeCleanUp firstCandidate= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"First coordinated migration", "// first\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		CoordinatedScopeCleanUp secondCandidate= new CoordinatedScopeCleanUp("candidate-b", //$NON-NLS-1$
				"Second coordinated migration", "\n// second", true, fixture.first()); //$NON-NLS-1$ //$NON-NLS-2$

		CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), firstCandidate, secondCandidate);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());

		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		assertEquals(1, root.getChildren().length);
		CoordinatedCleanUpChange atomic= findCoordinated(root);
		assertEquals(Set.of("candidate-a", "candidate-b"), Set.copyOf(atomic.getCandidateIds())); //$NON-NLS-1$ //$NON-NLS-2$
		assertEquals(Set.of(fixture.first(), fixture.second()), Set.copyOf(atomic.getCompilationUnits()));
	}

	@Test
	public void testBlankCandidateNamesFailWithProviderDiagnosticBeforeChanges() throws Exception {
		Fixture fixture= createFixture();
		for (String name : List.of("", " \t\n")) { //$NON-NLS-1$ //$NON-NLS-2$
			PreviewMetadataCleanUp cleanUp= new PreviewMetadataCleanUp(fixture.first(), Map.of(
					"id", "candidate-a", //$NON-NLS-1$ //$NON-NLS-2$
					"name", name, //$NON-NLS-1$
					"compilationUnits", List.of(fixture.first()))); //$NON-NLS-1$
			CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()), cleanUp);
			try {
				refactoring.checkAllConditions(new NullProgressMonitor());
				fail("A blank candidate name must be rejected during provider validation"); //$NON-NLS-1$
			} catch (CoreException expected) {
				String message= expected.getStatus().getMessage();
				assertTrue(message, message.contains("Invalid coordinated cleanup preview provider")); //$NON-NLS-1$
				assertTrue(message, message.contains(PreviewMetadataCleanUp.class.getName()));
				assertTrue(message, message.contains("non-blank")); //$NON-NLS-1$
				assertTrue(message, message.contains("name")); //$NON-NLS-1$
			}
			assertEquals(fixture.firstSource(), fixture.first().getSource());
			assertEquals(fixture.secondSource(), fixture.second().getSource());
		}
	}

	@Test
	public void testMissingAndNullCandidateNamesUseIdWithEmptyDescription() throws Exception {
		Fixture fixture= createFixture();
		for (boolean includeNullName : new boolean[] { false, true }) {
			Map<String, Object> metadata= new HashMap<>(Map.of(
					"id", "candidate-a", //$NON-NLS-1$ //$NON-NLS-2$
					"description", "", //$NON-NLS-1$ //$NON-NLS-2$
					"compilationUnits", List.of(fixture.first()))); //$NON-NLS-1$
			if (includeNullName) {
				metadata.put("name", null); //$NON-NLS-1$
			}
			CleanUpRefactoring refactoring= createRefactoring(List.of(fixture.first()),
					new PreviewMetadataCleanUp(fixture.first(), metadata));
			assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());
			CompositeChange root= (CompositeChange) refactoring.createChange(null);
			try {
				CoordinatedCleanUpChange atomic= findCoordinated(root);
				assertEquals("candidate-a", atomic.getName()); //$NON-NLS-1$
				assertEquals("", atomic.getDescription()); //$NON-NLS-1$
				assertEquals(1, atomic.getChanges().length);
				CompilationUnitChange fileChange= (CompilationUnitChange) atomic.getChanges()[0];
				assertEquals("// metadata\n" + fixture.firstSource(), //$NON-NLS-1$
						fileChange.getPreviewContent(new NullProgressMonitor()));
				assertEquals(fixture.firstSource(), fixture.first().getSource());
			} finally {
				root.dispose();
			}
		}
	}

	@Test
	public void testRepeatedCleanupMergesPreserveCompleteCategoriesInCoordinatedChange() throws Exception {
		IPackageFragment pack= fSourceFolder.createPackageFragment("test1", false, null); //$NON-NLS-1$
		String firstSource= "package test1;\npublic class First {}\n"; //$NON-NLS-1$
		String secondSource= "package test1;\npublic class Second {}\n"; //$NON-NLS-1$
		ICompilationUnit first= pack.createCompilationUnit("First.java", firstSource, false, null); //$NON-NLS-1$
		ICompilationUnit second= pack.createCompilationUnit("Second.java", secondSource, false, null); //$NON-NLS-1$

		GroupCategory api= new GroupCategory("migration.api", "API contract", //$NON-NLS-1$ //$NON-NLS-2$
				"Preserve the migrated declaration contract."); //$NON-NLS-1$
		GroupCategory references= new GroupCategory("migration.references", "Resolved references", //$NON-NLS-1$ //$NON-NLS-2$
				"Keep all resolved callers consistent with the declaration."); //$NON-NLS-1$
		GroupCategory documentation= new GroupCategory("migration.documentation", "Migration documentation", //$NON-NLS-1$ //$NON-NLS-2$
				"Retain the migration evidence associated with the edits."); //$NON-NLS-1$
		GroupCategorySet leadingCategories= new GroupCategorySet(new GroupCategory[] { api, references });
		GroupCategorySet typeCategories= new GroupCategorySet(new GroupCategory[] { references, documentation });
		GroupCategorySet trailingCategories= new GroupCategorySet(new GroupCategory[] { api, documentation });
		Map<String, GroupCategorySet> expectedCategories= Map.of(
				"Leading comment", leadingCategories, //$NON-NLS-1$
				"Type comment", typeCategories, //$NON-NLS-1$
				"Trailing comment", trailingCategories); //$NON-NLS-1$
		CategorizedInsertCleanUp leading= new CategorizedInsertCleanUp("Leading comment", //$NON-NLS-1$
				"// leading\n", source -> 0, leadingCategories); //$NON-NLS-1$
		CategorizedInsertCleanUp type= new CategorizedInsertCleanUp("Type comment", //$NON-NLS-1$
				"// type\n", source -> source.indexOf("public class "), typeCategories); //$NON-NLS-1$ //$NON-NLS-2$
		CategorizedInsertCleanUp trailing= new CategorizedInsertCleanUp("Trailing comment", //$NON-NLS-1$
				"// trailing\n", String::length, trailingCategories); //$NON-NLS-1$

		CleanUpRefactoring refactoring= new CleanUpRefactoring();
		refactoring.addCompilationUnit(first);
		refactoring.addCleanUp(new CategoryScopeCleanUp(first, second));
		// Three non-overlapping fixes force two successive calculateChange merges per file.
		refactoring.addCleanUp(leading);
		refactoring.addCleanUp(type);
		refactoring.addCleanUp(trailing);
		RefactoringStatus status= refactoring.checkAllConditions(new NullProgressMonitor());
		assertFalse(status.toString(), status.hasError());
		assertEquals(2, leading.fixInvocations);
		assertEquals(2, type.fixInvocations);
		assertEquals(2, trailing.fixInvocations);

		Map<ICompilationUnit, String> expectedPreviews= Map.of(
				first, "// leading\npackage test1;\n// type\npublic class First {}\n// trailing\n", //$NON-NLS-1$
				second, "// leading\npackage test1;\n// type\npublic class Second {}\n// trailing\n"); //$NON-NLS-1$
		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		try {
			assertEquals(1, root.getChildren().length);
			assertTrue(root.getChildren()[0] instanceof CoordinatedCleanUpChange);
			CoordinatedCleanUpChange coordinated= (CoordinatedCleanUpChange) root.getChildren()[0];
			assertEquals(Set.of(first, second), Set.copyOf(coordinated.getCompilationUnits()));
			assertEquals(2, coordinated.getChanges().length);
			Set<ICompilationUnit> changedUnits= new HashSet<>();
			for (Change child : coordinated.getChanges()) {
				assertTrue(child instanceof CompilationUnitChange);
				CompilationUnitChange fileChange= (CompilationUnitChange) child;
				ICompilationUnit unit= fileChange.getAdapter(ICompilationUnit.class);
				assertTrue(expectedPreviews.containsKey(unit));
				assertTrue(changedUnits.add(unit));
				TextEditBasedChangeGroup[] groups= fileChange.getChangeGroups();
				assertEquals(3, groups.length);
				Set<String> labels= new HashSet<>();
				for (TextEditBasedChangeGroup group : groups) {
					assertTrue(group.getTextEditGroup() instanceof CategorizedTextEditGroup);
					assertEquals(1, group.getTextEdits().length);
					assertTrue(labels.add(group.getName()));
					GroupCategorySet expected= expectedCategories.get(group.getName());
					assertNotNull(expected);
					assertCompleteCategories(expected, group.getGroupCategorySet());
				}
				assertEquals(expectedCategories.keySet(), labels);
				assertEquals(expectedPreviews.get(unit), fileChange.getPreviewContent(new NullProgressMonitor()));
			}
			assertEquals(expectedPreviews.keySet(), changedUnits);
			assertEquals(firstSource, first.getSource());
			assertEquals(secondSource, second.getSource());
		} finally {
			root.dispose();
		}
	}

	private Fixture createFixture() throws Exception {
		IPackageFragment pack= fSourceFolder.createPackageFragment("test1", false, null); //$NON-NLS-1$
		String firstSource= "package test1;\npublic class First {}\n"; //$NON-NLS-1$
		String secondSource= "package test1;\npublic class Second {}\n"; //$NON-NLS-1$
		String independentSource= "package test1;\npublic class Independent {}\n"; //$NON-NLS-1$
		ICompilationUnit first= pack.createCompilationUnit("First.java", firstSource, false, null); //$NON-NLS-1$
		ICompilationUnit second= pack.createCompilationUnit("Second.java", secondSource, false, null); //$NON-NLS-1$
		ICompilationUnit independent= pack.createCompilationUnit("Independent.java", independentSource, false, null); //$NON-NLS-1$
		return new Fixture(first, second, independent, firstSource, secondSource);
	}

	private static CleanUpRefactoring createRefactoring(List<ICompilationUnit> initialUnits,
			AbstractCleanUp... cleanUps) {
		CleanUpRefactoring refactoring= new CleanUpRefactoring();
		for (ICompilationUnit unit : initialUnits) {
			refactoring.addCompilationUnit(unit);
		}
		for (AbstractCleanUp cleanUp : cleanUps) {
			refactoring.addCleanUp(cleanUp);
		}
		return refactoring;
	}

	private static CoordinatedCleanUpChange findCoordinated(CompositeChange root) {
		for (Change child : root.getChildren()) {
			if (child instanceof CoordinatedCleanUpChange coordinated) {
				return coordinated;
			}
		}
		throw new AssertionError("No coordinated cleanup change found"); //$NON-NLS-1$
	}

	private static Change findIndependent(CompositeChange root) {
		for (Change child : root.getChildren()) {
			if (!(child instanceof CoordinatedCleanUpChange)) {
				return child;
			}
		}
		throw new AssertionError("No independent cleanup change found"); //$NON-NLS-1$
	}

	private RecoveryFixture createRecoveryFixture(boolean includeOrdinary, boolean ordinaryHasUndo,
			Failure failure) throws Exception {
		Fixture fixture= createFixture();
		String ordinarySource= fixture.independent().getSource();
		CoordinatedScopeCleanUp coordinated= new CoordinatedScopeCleanUp("candidate-a", //$NON-NLS-1$
				"Convert the coordinated API", "// coordinated\n", false, fixture.first(), fixture.second()); //$NON-NLS-1$ //$NON-NLS-2$
		CleanUpRefactoring refactoring= includeOrdinary
				? createRefactoring(List.of(fixture.first(), fixture.independent()), coordinated,
						new IndependentFileCleanUp(fixture.independent()))
				: createRefactoring(List.of(fixture.first()), coordinated);
		assertFalse(refactoring.checkAllConditions(new NullProgressMonitor()).hasError());
		CompositeChange root= (CompositeChange) refactoring.createChange(null);
		CoordinatedCleanUpChange candidate= findCoordinated(root);
		Change[] files= candidate.getChanges();
		assertEquals(2, files.length);
		assertTrue(files[0] instanceof CompilationUnitChange);
		assertTrue(files[1] instanceof CompilationUnitChange);
		assertEquals(fixture.first(), files[0].getAdapter(ICompilationUnit.class));
		assertEquals(fixture.second(), files[1].getAdapter(ICompilationUnit.class));
		CompositeChange delegate= (CompositeChange) files[0].getParent();
		assertSame(delegate, files[1].getParent());
		assertNull(delegate.getParent());
		List<String> events= new ArrayList<>();
		RecordingChange first= new RecordingChange(files[0], "first", events, Failure.NONE, true); //$NON-NLS-1$
		RecordingChange failing= new RecordingChange(files[1], "second", events, failure, true); //$NON-NLS-1$
		for (Change child : files) {
			assertTrue(delegate.remove(child));
		}
		delegate.add(first);
		delegate.add(failing);
		RecordingChange ordinary= null;
		if (includeOrdinary) {
			Change independent= findIndependent(root);
			assertTrue(independent instanceof CompilationUnitChange);
			ordinary= new RecordingChange(independent, "ordinary", events, Failure.NONE, ordinaryHasUndo); //$NON-NLS-1$
			assertTrue(root.remove(independent));
			assertTrue(root.remove(candidate));
			root.add(ordinary);
			root.add(candidate);
		}
		root.initializeValidationData(new NullProgressMonitor());
		assertFalse(root.isValid(new NullProgressMonitor()).hasError());
		return new RecoveryFixture(fixture, root, candidate, delegate, first, failing, ordinary,
				events, ordinarySource);
	}

	private static void assertOpaqueFailedCandidate(RecoveryFixture recovery) {
		assertArrayEquals(new Change[] { recovery.candidate() }, recovery.root().getChildren());
		assertFalse(recovery.root().getChildren()[0] instanceof CompositeChange);
		assertSame(recovery.root(), recovery.candidate().getParent());
		assertNull(recovery.delegate().getParent());
		assertArrayEquals(new Change[] { recovery.failing() }, recovery.candidate().getChanges());
		assertSame(recovery.delegate(), recovery.failing().getParent());
	}

	private static void performRecovery(CompositeChange root) throws CoreException {
		Change undo= root.getUndoUntilException();
		assertNotNull("The root must retain Undo for every successfully executed child", undo); //$NON-NLS-1$
		undo.initializeValidationData(new NullProgressMonitor());
		assertFalse(undo.isValid(new NullProgressMonitor()).hasError());
		Change redo= undo.perform(new NullProgressMonitor());
		if (redo != null) {
			redo.dispose();
		}
	}

	private static void disposeRecovery(RecoveryFixture recovery) {
		Change undo= recovery.root().getUndoUntilException();
		if (undo == null) {
			undo= recovery.delegate().getUndoUntilException();
		}
		if (undo != null) {
			undo.dispose();
		}
		recovery.root().dispose();
	}

	private enum Failure {
		NONE, CORE, CANCEL
	}

	/** Records lifecycle calls while performing the real compilation-unit edits. */
	private static final class RecordingChange extends Change {
		private final Change delegate;
		private final String event;
		private final List<String> events;
		private final Failure failure;
		private final boolean providesUndo;
		private int disposeCount;

		RecordingChange(Change delegate, String event, List<String> events, Failure failure,
				boolean providesUndo) {
			this.delegate= delegate;
			this.event= event;
			this.events= events;
			this.failure= failure;
			this.providesUndo= providesUndo;
		}

		@Override
		public String getName() {
			return delegate.getName();
		}

		@Override
		public void initializeValidationData(IProgressMonitor pm) {
			delegate.initializeValidationData(pm);
		}

		@Override
		public RefactoringStatus isValid(IProgressMonitor pm) throws CoreException {
			return delegate.isValid(pm);
		}

		@Override
		public Change perform(IProgressMonitor pm) throws CoreException {
			events.add(event);
			if (failure == Failure.CORE) {
				throw new CoreException(new Status(IStatus.ERROR, "org.eclipse.jdt.ui.tests", //$NON-NLS-1$
						"Injected failure in " + event)); //$NON-NLS-1$
			}
			if (failure == Failure.CANCEL) {
				throw new OperationCanceledException("Injected cancellation in " + event); //$NON-NLS-1$
			}
			Change undo= delegate.perform(pm);
			if (undo == null) {
				return null;
			}
			if (!providesUndo) {
				undo.dispose();
				return null;
			}
			return new RecordingChange(undo, "undo:" + event, events, Failure.NONE, true); //$NON-NLS-1$
		}

		@Override
		public void dispose() {
			disposeCount++;
			delegate.dispose();
		}

		@Override
		public Object getModifiedElement() {
			return delegate.getModifiedElement();
		}
	}

	private record RecoveryFixture(Fixture source, CompositeChange root, CoordinatedCleanUpChange candidate,
			CompositeChange delegate, RecordingChange first, RecordingChange failing, RecordingChange ordinary,
			List<String> events, String ordinarySource) {
	}

	private record Fixture(ICompilationUnit first, ICompilationUnit second, ICompilationUnit independent,
			String firstSource, String secondSource) {
	}

	public static final class CoordinatedScopeCleanUp extends AbstractCleanUp {
		private final String id;
		private final String name;
		private final String insertedText;
		private final boolean append;
		private final List<ICompilationUnit> affectedUnits;

		CoordinatedScopeCleanUp(String id, String name, String insertedText, boolean append,
				ICompilationUnit... affectedUnits) {
			this.id= id;
			this.name= name;
			this.insertedText= insertedText;
			this.append= append;
			this.affectedUnits= List.of(affectedUnits);
		}

		public Collection<ICompilationUnit> expandCleanUpScope(IJavaProject project,
				Collection<ICompilationUnit> currentScope, IProgressMonitor monitor) {
			return affectedUnits;
		}

		public Map<String, ?> getCoordinatedCleanUpPreview(IJavaProject project) {
			return Map.of(
					"id", id, //$NON-NLS-1$
					"name", name, //$NON-NLS-1$
					"description", "This migration is valid only when all affected source files are applied together.", //$NON-NLS-1$ //$NON-NLS-2$
					"compilationUnits", affectedUnits, //$NON-NLS-1$
					"details", List.of("All affected declarations and references were resolved.")); //$NON-NLS-1$ //$NON-NLS-2$
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) throws CoreException {
			ICompilationUnit unit= context.getCompilationUnit().getPrimary();
			if (!affectedUnits.contains(unit)) {
				return null;
			}
			int offset= append ? unit.getSource().length() : 0;
			return progressMonitor -> {
				CompilationUnitChange change= new CompilationUnitChange(name, unit);
				MultiTextEdit root= new MultiTextEdit();
				InsertEdit edit= new InsertEdit(offset, insertedText);
				root.addChild(edit);
				change.setEdit(root);
				change.addTextEditGroup(new TextEditGroup(name, edit));
				return change;
			};
		}
	}

	private record Candidate(String id, String name, ICompilationUnit unit, String text) {
	}

	public static final class PreviewMetadataCleanUp extends AbstractCleanUp {
		private final ICompilationUnit unit;
		private final Map<String, ?> metadata;

		PreviewMetadataCleanUp(ICompilationUnit unit, Map<String, ?> metadata) {
			this.unit= unit;
			this.metadata= metadata;
		}

		public Map<String, ?> getCoordinatedCleanUpPreview(IJavaProject project) {
			return metadata;
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) {
			if (!unit.equals(context.getCompilationUnit().getPrimary())) {
				return null;
			}
			return new TextEditFix(new InsertEdit(0, "// metadata\n"), unit, "Metadata cleanup"); //$NON-NLS-1$ //$NON-NLS-2$
		}
	}

	public static final class DisjointCoordinatedCleanUp extends AbstractCleanUp {
		private final List<Candidate> candidates;

		DisjointCoordinatedCleanUp(Candidate... candidates) {
			this.candidates= List.of(candidates);
		}

		public Collection<ICompilationUnit> expandCleanUpScope(IJavaProject project,
				Collection<ICompilationUnit> currentScope, IProgressMonitor monitor) {
			return candidates.stream().map(Candidate::unit).toList();
		}

		public Collection<Map<String, ?>> getCoordinatedCleanUpPreview(IJavaProject project) {
			return candidates.stream().<Map<String, ?>>map(candidate -> Map.<String, Object>of(
					"id", candidate.id(), //$NON-NLS-1$
					"name", candidate.name(), //$NON-NLS-1$
					"description", "One independently selectable coordinated candidate.", //$NON-NLS-1$ //$NON-NLS-2$
					"compilationUnits", List.of(candidate.unit()), //$NON-NLS-1$
					"details", List.of("The candidate scope is closed."))) //$NON-NLS-1$ //$NON-NLS-2$
					.toList();
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) {
			ICompilationUnit unit= context.getCompilationUnit().getPrimary();
			Candidate candidate= candidates.stream().filter(value -> value.unit().equals(unit)).findFirst().orElse(null);
			if (candidate == null) {
				return null;
			}
			return progressMonitor -> {
				CompilationUnitChange change= new CompilationUnitChange(candidate.name(), unit);
				MultiTextEdit root= new MultiTextEdit();
				root.addChild(new InsertEdit(0, candidate.text()));
				change.setEdit(root);
				return change;
			};
		}
	}

	private static void assertCompleteCategories(GroupCategorySet expected, GroupCategorySet actual) {
		List<GroupCategory> expectedCategories= expected.asList();
		List<GroupCategory> actualCategories= actual.asList();
		assertEquals(expectedCategories.size(), actualCategories.size());
		// GroupCategory equality compares IDs; names and descriptions need separate checks.
		assertEquals(Set.copyOf(expectedCategories), Set.copyOf(actualCategories));
		for (GroupCategory category : expectedCategories) {
			GroupCategory actualCategory= actualCategories.stream().filter(category::equals).findFirst().orElseThrow();
			assertEquals(category.getName(), actualCategory.getName());
			assertEquals(category.getDescription(), actualCategory.getDescription());
		}
	}

	private static final class CategorizedInsertCleanUp extends AbstractCleanUp {
		private final String label;
		private final String insertedText;
		private final ToIntFunction<String> offset;
		private final GroupCategorySet categories;
		private int fixInvocations;

		CategorizedInsertCleanUp(String label, String insertedText, ToIntFunction<String> offset,
				GroupCategorySet categories) {
			this.label= label;
			this.insertedText= insertedText;
			this.offset= offset;
			this.categories= categories;
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) throws CoreException {
			fixInvocations++;
			ICompilationUnit unit= context.getCompilationUnit();
			int insertionOffset= offset.applyAsInt(unit.getSource());
			return progressMonitor -> {
				CompilationUnitChange change= new CompilationUnitChange(label, unit);
				InsertEdit edit= new InsertEdit(insertionOffset, insertedText);
				MultiTextEdit root= new MultiTextEdit();
				root.addChild(edit);
				change.setEdit(root);
				change.addTextEditGroup(new CategorizedTextEditGroup(label, edit, categories));
				return change;
			};
		}
	}

	public static final class CategoryScopeCleanUp extends AbstractCleanUp {
		private final List<ICompilationUnit> affectedUnits;

		CategoryScopeCleanUp(ICompilationUnit... affectedUnits) {
			this.affectedUnits= List.of(affectedUnits);
		}

		public Collection<ICompilationUnit> expandCleanUpScope(IJavaProject project,
				Collection<ICompilationUnit> currentScope, IProgressMonitor monitor) {
			return affectedUnits;
		}

		public Map<String, ?> getCoordinatedCleanUpPreview(IJavaProject project) {
			return Map.of(
					"id", "categorized-candidate", //$NON-NLS-1$ //$NON-NLS-2$
					"name", "Categorized migration", //$NON-NLS-1$ //$NON-NLS-2$
					"description", "Keep all categorized source changes together.", //$NON-NLS-1$ //$NON-NLS-2$
					"compilationUnits", affectedUnits); //$NON-NLS-1$
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) {
			return null;
		}
	}

	private static final class IndependentFileCleanUp extends AbstractCleanUp {
		private final ICompilationUnit affectedUnit;

		IndependentFileCleanUp(ICompilationUnit affectedUnit) {
			this.affectedUnit= affectedUnit;
		}

		@Override
		public ICleanUpFix createFix(CleanUpContext context) {
			ICompilationUnit unit= context.getCompilationUnit().getPrimary();
			if (!affectedUnit.equals(unit)) {
				return null;
			}
			return progressMonitor -> {
				CompilationUnitChange change= new CompilationUnitChange("Independent local cleanup", unit); //$NON-NLS-1$
				MultiTextEdit root= new MultiTextEdit();
				root.addChild(new InsertEdit(0, "// independent\n")); //$NON-NLS-1$
				change.setEdit(root);
				return change;
			};
		}
	}
}
