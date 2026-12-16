from fastapi import APIRouter, Depends
from pydantic import BaseModel


class AiSubtitleConfig(BaseModel):
    mode: str = "off"          # off | missing_only | all
    model: str = "medium"      # tiny | base | small | medium | large-v3
    language: str = "auto"
    output_mode: str = "external_srt"  # external_srt | embed_mkv


class CreateJobInput(BaseModel):
    batch_id: str
    downscale_enabled: bool = True
    target_height: str = "720p"
    preset: str = "medium"
    crf: int = 23
    use_nvenc: bool = False
    output_format: str = "mkv"
    ai_subtitles: AiSubtitleConfig = AiSubtitleConfig()


def build_router(ctx, require_auth):
    r = APIRouter(prefix="/api/v1/jobs", dependencies=[Depends(require_auth)])

    @r.get("")
    def list_jobs():
        return {"jobs": ctx.jobs.list()}

    @r.post("", status_code=202)
    def create_job(body: CreateJobInput):
        return ctx.jobs.create(body.batch_id, body.model_dump())

    @r.get("/{jid}")
    def get_job(jid: str):
        return ctx.jobs.get(jid)

    @r.get("/{jid}/outputs")
    def job_outputs(jid: str):
        return {"job_id": jid, "files": ctx.jobs.output_files(jid)}

    @r.post("/{jid}/cancel")
    def cancel_job(jid: str):
        return ctx.jobs.cancel(jid)

    @r.delete("/{jid}")
    def delete_job(jid: str):
        ctx.jobs.delete(jid)
        return {"deleted": jid}

    return r
