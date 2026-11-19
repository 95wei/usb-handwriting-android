package local.plotter;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class PlotChecks {
    public static void main(String[] args) {
        List<PlotJob.Point> sample = Arrays.asList(new PlotJob.Point(2, 3), new PlotJob.Point(8, 3));
        PlotJob job = new PlotJob(null, null, 5, 5, 22, 10, 600, Collections.singletonList(sample));
        job.validate();
        near(job.previewWidth(), 27);
        near(job.previewHeight(), 15);
        PlotJob.Origin origin = new PlotJob.Origin(10, 30, 1);
        PlotJob.Origin first = job.pointAt(origin, sample.get(0));
        near(first.x, 17);
        near(first.y, 22);
        near(PlotJob.MAX_PEN_DEPTH, 4);
        if (!PlotJob.xyCommand(origin, first, 600).equals("$J=G91 G21 X7.000 Y-8.000 F600"))
            throw new AssertionError("Unexpected motion command");
        if (!PlotJob.zCommand(0.2).equals("$J=G91 G21 Z0.200 F30"))
            throw new AssertionError("Unexpected pen command");
        List<PlotJob.Origin> steps = PlotJob.steps(origin, first);
        PlotJob.Origin last = origin;
        for (PlotJob.Origin next : steps) {
            if (Math.hypot(next.x - last.x, next.y - last.y) > PlotJob.MAX_XY_STEP + 1e-6)
                throw new AssertionError("Unbounded segment");
            last = next;
        }
        near(last.x, first.x);
        near(last.y, first.y);
        GrblStatus report = GrblStatus.parse("<Idle|MPos:1.000,-0.500,0.000|Bf:15,512|WCO:0.100,0.200,0.000>",
                25.4, null);
        if (!report.idle()) throw new AssertionError("Idle not recognized");
        near(report.machine.x, 25.4);
        near(report.machine.y, -12.7);
        GrblStatus next = GrblStatus.parse("<Run|WPos:0.900,-0.700,0.000>", 25.4, report.workOffset);
        near(next.machine.x, 25.4);
        near(next.machine.y, -12.7);
        if (next.idle()) throw new AssertionError("Running treated as idle");
        PlotJob userRange = new PlotJob(80d, 60d, 5, 5, 22, 10, 600, job.strokes);
        userRange.validate();
        near(userRange.previewWidth(), 80);
        near(userRange.previewHeight(), 60);
        PlotJob oneLimit = new PlotJob(null, 60d, 5, 5, 22, 10, 600, job.strokes);
        oneLimit.validate();
        near(oneLimit.previewWidth(), 27);
        near(oneLimit.previewHeight(), 60);
        new PlotJob(null, null, 130, 185, 22, 10, 600, job.strokes).validate();
        invalid(new PlotJob(80d, null, 65, 0, 22, 10, 600, job.strokes));
        invalid(new PlotJob(210d, 180d, 0, 0, 22, 10, 600, job.strokes));
        invalid(new PlotJob(null, null, 180, 0, 22, 10, 600, job.strokes));
        invalid(new PlotJob(null, null, 0, 0, Double.NaN, 10, 600, job.strokes));
        System.out.println("Coordinate, travel, bounds and GRBL report checks passed.");
    }

    private static void invalid(PlotJob job) {
        try {
            job.validate();
            throw new AssertionError("Invalid placement accepted");
        } catch (IllegalArgumentException expected) { }
    }

    private static void near(double value, double expected) {
        if (Math.abs(value - expected) > 1e-5) throw new AssertionError(value + " != " + expected);
    }
}
