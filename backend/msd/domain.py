"""Wires the domain managers onto a Context (kept apart so context.py stays small and importable early)."""


class _NoJobs:
    def active_job_id(self):
        return None

    def get(self, _id):
        return {}

    def queue_length(self):
        return 0

    def cancel_all(self):
        return 0

    def close(self):
        pass


class _NoSources:
    def shed_optional(self):
        return 0

    def close(self):
        pass


def attach(ctx):
    ctx.jobs = _NoJobs()
    ctx.sources = _NoSources()
    ctx.engine = None
