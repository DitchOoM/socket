package com.ditchoom.file

/** Whether Android waits for the drive always is not decided: [Durability.OnDisk] here is all that takes. */
internal actual val onABatteryThatIsNotLow: Durability = Durability.InSystem
