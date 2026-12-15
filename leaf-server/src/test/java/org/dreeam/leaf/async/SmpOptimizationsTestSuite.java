package org.dreeam.leaf.async;

import org.dreeam.leaf.async.xp.AsyncExperienceExecutorTest;
import org.junit.platform.suite.api.IncludeTags;
import org.junit.platform.suite.api.SelectClasses;
import org.junit.platform.suite.api.Suite;
import org.junit.platform.suite.api.SuiteDisplayName;

@Suite
@SuiteDisplayName("SMP Optimizations Test Suite")
@IncludeTags("Normal")
@SelectClasses({
    ChunkLoadProfilerTest.class,
    MinecartHopperCooldownTest.class,
    AsyncExperienceExecutorTest.class
})
public class SmpOptimizationsTestSuite {
}
