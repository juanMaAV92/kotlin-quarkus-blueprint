-- Spellings other programs use, mapped to the levels of the contract.
local LEVELS = {
    warning = "warn",
    severe = "error",
    err = "error",
    critical = "fatal",
    trace = "debug",
    fine = "debug",
    finer = "debug",
    finest = "debug",
    config = "debug",
}

function normalize(tag, timestamp, record)
    if type(record["level"]) == "string" then
        local level = string.lower(record["level"])
        record["level"] = LEVELS[level] or level
    else
        record["level"] = "unknown"
    end
    if record["message"] == nil and record["log"] ~= nil then
        record["message"] = record["log"]
        record["log"] = nil
    end
    -- 2: the record changed, its timestamp did not.
    return 2, timestamp, record
end
