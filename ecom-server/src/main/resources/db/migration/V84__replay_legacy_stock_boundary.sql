-- At the transition from orders to stock, a null cursor used to hide uncounted order pages.
-- Mark only pre-upgrade active batches. Normal restarts must resume from the committed phase.
update platform_sync set page_token='{"legacy":true}'
where state in ('QUEUED','RUNNING') and phase='STOCK' and page_token is null and pages>0;
