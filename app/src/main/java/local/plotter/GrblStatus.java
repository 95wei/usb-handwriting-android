package local.plotter;

final class GrblStatus {
    final String state;
    final PlotJob.Origin machine;
    final PlotJob.Origin workOffset;

    private GrblStatus(String state, PlotJob.Origin machine, PlotJob.Origin workOffset) {
        this.state = state;
        this.machine = machine;
        this.workOffset = workOffset;
    }

    boolean idle() { return "Idle".equals(state); }

    boolean hasWork() { return "Run".equals(state) || state.startsWith("Hold"); }

    boolean stopped() { return idle() || "Hold:0".equals(state); }

    GrblStatus scaled(double factor) {
        if (factor == 1) return this;
        return new GrblStatus(state, scaled(machine, factor), scaled(workOffset, factor));
    }

    private static PlotJob.Origin scaled(PlotJob.Origin value, double factor) {
        return value == null ? null : new PlotJob.Origin(value.x * factor, value.y * factor, value.z * factor);
    }

    static GrblStatus parse(String message, double unit, PlotJob.Origin knownOffset) {
        String[] fields = message.substring(1, message.length() - 1).split("\\|");
        PlotJob.Origin machine = null, work = null, offset = knownOffset;
        for (String field : fields) {
            if (field.startsWith("MPos:")) machine = vector(field.substring(5), unit);
            if (field.startsWith("WPos:")) work = vector(field.substring(5), unit);
            if (field.startsWith("WCO:")) offset = vector(field.substring(4), unit);
        }
        if (machine == null && work != null && offset != null) {
            machine = new PlotJob.Origin(work.x + offset.x, work.y + offset.y, work.z + offset.z);
        }
        return new GrblStatus(fields[0], machine, offset);
    }

    private static PlotJob.Origin vector(String text, double unit) {
        String[] xyz = text.split(",");
        if (xyz.length != 3) throw new IllegalArgumentException("控制板坐标格式异常");
        double x = Double.parseDouble(xyz[0]) * unit;
        double y = Double.parseDouble(xyz[1]) * unit;
        double z = Double.parseDouble(xyz[2]) * unit;
        if (!Double.isFinite(x) || !Double.isFinite(y) || !Double.isFinite(z))
            throw new IllegalArgumentException("控制板坐标无效");
        return new PlotJob.Origin(x, y, z);
    }
}
