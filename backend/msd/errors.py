class ApiError(Exception):
    def __init__(self, status, code, message, detail=None):
        super().__init__(message)
        self.status, self.code, self.message, self.detail = status, code, message, detail

    def body(self):
        e = {"code": self.code, "message": self.message}
        if self.detail is not None:
            e["detail"] = self.detail
        return {"error": e}


def not_found(what="resource"):
    return ApiError(404, "not_found", f"{what} not found")


def bad_request(msg, detail=None):
    return ApiError(400, "bad_request", msg, detail)


def busy(msg):
    return ApiError(409, "busy", msg)


def not_ready(msg):
    return ApiError(409, "not_ready", msg)
