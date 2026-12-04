-- Only loaded by the temporary E3.1 integration-test container.
CREATE ROLE market_runtime NOLOGIN;
CREATE SCHEMA market_data;
GRANT USAGE ON SCHEMA public, market_data TO market_runtime;
CREATE TABLE public.position (ticker TEXT NOT NULL);
GRANT SELECT (ticker) ON public.position TO market_runtime;
