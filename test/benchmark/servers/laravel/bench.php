<?php

// Added to a new Laravel application by setup.sh: a route with no middleware
// group, so that no session or cookie work is done for it.
use Illuminate\Support\Facades\Route;

Route::get('/', fn () => response('Hello, World!', 200, ['Content-Type' => 'text/plain']));
