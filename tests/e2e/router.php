<?php
// Stand in for the two scoreboard ProxyPass routes from apache.conf.
$path = parse_url($_SERVER['REQUEST_URI'], PHP_URL_PATH);
if ($path === '/icat/api/teams' || $path === '/icat/api/scoreboard') {
    header('Content-Type: application/json');
    readfile(getenv('KATALYZER_URL') . substr($path, strlen('/icat/api')));
    return true;
}
return false;
